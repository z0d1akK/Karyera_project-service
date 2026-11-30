package com.zodiakk.projectservice.task.service.impl;

import com.zodiakk.projectservice.board.entity.BoardColumn;
import com.zodiakk.projectservice.board.entity.ProjectBoard;
import com.zodiakk.projectservice.board.exception.column.BoardColumnNotFoundException;
import com.zodiakk.projectservice.board.repository.BoardColumnRepository;
import com.zodiakk.projectservice.board.repository.ProjectBoardRepository;
import com.zodiakk.projectservice.common.constants.EventConstants;
import com.zodiakk.projectservice.common.dto.PageRequestDto;
import com.zodiakk.projectservice.common.enums.TaskRelationType;
import com.zodiakk.projectservice.integration.service.EmployeeDirectoryService;
import com.zodiakk.projectservice.outbox.service.OutboxEventService;
import com.zodiakk.projectservice.project.entity.Project;
import com.zodiakk.projectservice.project.entity.ProjectAssignment;
import com.zodiakk.projectservice.project.repository.ProjectAssignmentRepository;
import com.zodiakk.projectservice.project.exception.project.ProjectNotFoundException;
import com.zodiakk.projectservice.project.repository.ProjectRepository;
import com.zodiakk.projectservice.task.dto.request.action.TaskBoardPositionUpdateRequestDto;
import com.zodiakk.projectservice.task.dto.request.action.TaskParentUpdateRequestDto;
import com.zodiakk.projectservice.task.dto.request.create.ProjectTaskCreateRequestDto;
import com.zodiakk.projectservice.task.dto.request.filter.ProjectTaskFilterDto;
import com.zodiakk.projectservice.task.dto.request.update.ProjectTaskUpdateRequestDto;
import com.zodiakk.projectservice.task.dto.response.ProjectTaskResponseDto;
import com.zodiakk.projectservice.task.entity.ProjectTask;
import com.zodiakk.projectservice.task.entity.TaskAssignee;
import com.zodiakk.projectservice.task.entity.TaskRelation;
import com.zodiakk.projectservice.task.entity.TaskType;
import com.zodiakk.projectservice.task.exception.task.CrossProjectParentException;
import com.zodiakk.projectservice.task.exception.task.InvalidParentTaskTypeException;
import com.zodiakk.projectservice.task.exception.task.ProjectTaskNotFoundException;
import com.zodiakk.projectservice.task.exception.task.TaskArchivedException;
import com.zodiakk.projectservice.task.exception.task.TaskBlockedException;
import com.zodiakk.projectservice.task.exception.task.TaskHasChildrenException;
import com.zodiakk.projectservice.task.exception.task.TaskHierarchyCycleException;
import com.zodiakk.projectservice.task.exception.type.TaskTypeInactiveException;
import com.zodiakk.projectservice.task.exception.type.TaskTypeNotFoundException;
import com.zodiakk.projectservice.task.mapper.ProjectTaskMapper;
import com.zodiakk.projectservice.task.mapper.TaskAssigneeMapper;
import com.zodiakk.projectservice.task.repository.ProjectTaskRepository;
import com.zodiakk.projectservice.task.repository.TaskAssigneeRepository;
import com.zodiakk.projectservice.task.repository.TaskRelationRepository;
import com.zodiakk.projectservice.task.repository.TaskTypeRepository;
import com.zodiakk.projectservice.task.repository.specification.projectTask.ProjectTaskPageableFactory;
import com.zodiakk.projectservice.task.repository.specification.projectTask.ProjectTaskSpecification;
import com.zodiakk.projectservice.task.service.ProjectTaskService;
import com.zodiakk.projectservice.task.service.TaskActivityService;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.orm.ObjectOptimisticLockingFailureException;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import com.zodiakk.projectservice.common.tx.WriteTransactions;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.*;
import java.util.function.Function;
import java.util.stream.Collectors;

@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class ProjectTaskServiceImpl implements ProjectTaskService {

    private static final String ACTION_CREATED = "TASK_CREATED";

    private static final String ACTION_UPDATED = "TASK_UPDATED";

    private static final String ACTION_MOVED = "TASK_MOVED";

    private static final String ACTION_ARCHIVED = "TASK_ARCHIVED";

    private static final String ACTION_PARENT_CHANGED = "TASK_PARENT_CHANGED";

    private static final BigDecimal POSITION_STEP = BigDecimal.valueOf(1024);

    private static final BigDecimal MIN_POSITION_GAP = BigDecimal.valueOf(0.000001);

    private static final Map<String, Set<String>> ALLOWED_CHILDREN = Map.of(
            "EPIC", Set.of("STORY", "TASK", "BUG"),
            "STORY", Set.of("SUBTASK"),
            "TASK", Set.of("SUBTASK"),
            "BUG", Set.of("SUBTASK")
    );

    private final ProjectTaskRepository projectTaskRepository;

    private final ProjectRepository projectRepository;

    private final BoardColumnRepository boardColumnRepository;

    private final ProjectBoardRepository projectBoardRepository;

    private final TaskTypeRepository taskTypeRepository;

    private final TaskAssigneeRepository taskAssigneeRepository;

    private final TaskRelationRepository taskRelationRepository;

    private final ProjectTaskMapper projectTaskMapper;

    private final TaskAssigneeMapper taskAssigneeMapper;

    private final TaskActivityService taskActivityService;

    private final ProjectAssignmentRepository projectAssignmentRepository;

    private final OutboxEventService outboxEventService;

    private final EmployeeDirectoryService employeeDirectoryService;

    private PlatformTransactionManager transactionManager;

    @Autowired(required = false)
    public void setTransactionManager(PlatformTransactionManager transactionManager) {
        this.transactionManager = transactionManager;
    }

    @Override
    @PreAuthorize("@projectAccess.canViewProject(#projectId)")
    public Page<ProjectTaskResponseDto> findAll(
            UUID projectId,
            ProjectTaskFilterDto filter,
            PageRequestDto pageRequest
    ) {
        filter.setProjectId(projectId);

        if (filter.getArchived() == null) {
            filter.setArchived(false);
        }

        Pageable pageable = ProjectTaskPageableFactory.create(pageRequest);

        Page<ProjectTask> page = projectTaskRepository.findAll(
                ProjectTaskSpecification.filter(filter),
                pageable
        );

        String projectCode = projectRepository.findById(projectId)
                .map(Project::getCode)
                .orElse("");

        TaskResponseLookups lookups = loadLookups(page.getContent());

        return page.map(task -> toResponseDto(task, projectCode, lookups));
    }

    @Override
    @PreAuthorize("@projectAccess.canViewTask(#id)")
    public ProjectTaskResponseDto getById(UUID id) {
        ProjectTask task = findById(id);
        Project project = requireProject(task.getProjectId());

        return toResponseDto(task, project.getCode());
    }

    @Override
    @PreAuthorize("@projectAccess.canEditProject(#projectId)")
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public ProjectTaskResponseDto create(UUID projectId, ProjectTaskCreateRequestDto request) {
        request.setProjectId(projectId);
        UUID reporterEmployeeId = employeeDirectoryService.getCurrentEmployee().getEmployeeId();

        return WriteTransactions.execute(transactionManager, () -> {
            Project project = projectRepository.findByIdForUpdate(projectId)
                    .orElseThrow(() -> new ProjectNotFoundException(projectId));

            TaskType taskType = requireActiveTaskType(request.getTaskTypeId());
            BoardColumn column = requireColumn(projectId, request.getColumnId());

            if (request.getParentTaskId() != null) {
                validateParent(projectId, taskType, request.getParentTaskId(), null);
            }

            Long nextTaskNumber = projectTaskRepository.findMaxTaskNumber(projectId) + 1;
            BigDecimal position = nextPosition(column.getId());

            ProjectTask task = projectTaskMapper.toEntity(request);
            task.setTaskNumber(nextTaskNumber);
            task.setBoardPosition(position);
            task.setReporterEmployeeId(reporterEmployeeId);
            task.setCompletedAt(Boolean.TRUE.equals(column.getIsTerminal()) ? now() : null);

            ProjectTask saved = projectTaskRepository.save(task);

            taskActivityService.record(
                    saved.getId(),
                    reporterEmployeeId,
                    ACTION_CREATED,
                    payload(
                            "title", saved.getTitle(),
                            "taskTypeId", saved.getTaskTypeId(),
                            "columnId", saved.getColumnId(),
                            "parentTaskId", saved.getParentTaskId()
                    )
            );

            if (saved.getCompletedAt() != null) {
                saveCompletedEvent(saved, null);
            }

            return toResponseDto(saved, project.getCode());
        });
    }

    @Override
    @PreAuthorize("@projectAccess.canEditTask(#id)")
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public ProjectTaskResponseDto update(UUID id, ProjectTaskUpdateRequestDto request) {
        UUID actorEmployeeId = currentEmployeeId();

        return WriteTransactions.execute(transactionManager, () -> updateLocked(id, request, actorEmployeeId));
    }

    private ProjectTaskResponseDto updateLocked(
            UUID id,
            ProjectTaskUpdateRequestDto request,
            UUID actorEmployeeId
    ) {
        ProjectTask task = projectTaskRepository.findByIdForUpdate(id)
                .orElseThrow(() -> new ProjectTaskNotFoundException(id));

        if (task.getArchivedAt() != null) {
            throw new TaskArchivedException(id);
        }

        requireExpectedVersion(request.getExpectedVersion(), task);

        Project project = requireProject(task.getProjectId());

        Map<String, Object> changes = new LinkedHashMap<>();

        if (request.getTaskTypeId() != null && !request.getTaskTypeId().equals(task.getTaskTypeId())) {
            TaskType taskType = requireActiveTaskType(request.getTaskTypeId());
            validateChildrenTypes(task, taskType);

            if (task.getParentTaskId() != null) {
                validateParent(task.getProjectId(), taskType, task.getParentTaskId(), task.getId());
            }

            changes.put("taskTypeId", task.getTaskTypeId());
        }

        UUID previousColumnId = task.getColumnId();
        OffsetDateTime previousCompletedAt = task.getCompletedAt();

        if (request.getColumnId() != null && !request.getColumnId().equals(task.getColumnId())) {
            BoardColumn column = requireColumn(task.getProjectId(), request.getColumnId());
            rejectBlockedCompletion(task, column);
            applyColumnChange(task, column);
            changes.put("columnId", previousColumnId);
        }

        if (request.getParentTaskId() != null
                && !request.getParentTaskId().equals(task.getParentTaskId())) {
            TaskType taskType = requireTaskType(task.getTaskTypeId());
            validateParent(task.getProjectId(), taskType, request.getParentTaskId(), task.getId());
            changes.put("parentTaskId", task.getParentTaskId());
        }

        if (request.getComplexity() != null && request.getComplexity() != task.getComplexity()) {
            changes.put("complexity", task.getComplexity());
        }

        addChange(changes, "title", task.getTitle(), request.getTitle());
        addChange(changes, "description", task.getDescription(), request.getDescription());
        addChange(changes, "priority", task.getPriority(), request.getPriority());
        addChange(changes, "storyPoints", task.getStoryPoints(), request.getStoryPoints());
        addChange(changes, "estimatedMinutes", task.getEstimatedMinutes(), request.getEstimatedMinutes());
        addChange(changes, "dueDate", task.getDueDate(), request.getDueDate());

        var previousComplexity = task.getComplexity();

        projectTaskMapper.updateEntity(request, task);

        ProjectTask saved = projectTaskRepository.save(task);

        if (!changes.isEmpty()) {
            taskActivityService.record(saved.getId(), actorEmployeeId, ACTION_UPDATED, changes);
        }

        if (previousColumnId != null && !previousColumnId.equals(saved.getColumnId())) {
            emitCompletionEvents(saved, previousColumnId, previousCompletedAt);
        }

        if (request.getComplexity() != null
                && request.getComplexity() != previousComplexity) {
            outboxEventService.saveEvent(
                    saved.getId(),
                    EventConstants.AGGREGATE_PROJECT_TASK,
                    EventConstants.PROJECT_TASK_COMPLEXITY_CHANGED,
                    EventConstants.DEFAULT_EVENT_VERSION,
                    payload(
                            "taskId", saved.getId(),
                            "projectId", saved.getProjectId(),
                            "previousComplexity", previousComplexity,
                            "complexity", saved.getComplexity()
                    )
            );
        }

        return toResponseDto(saved, project.getCode());
    }

    @Override
    @PreAuthorize("@projectAccess.canEditTask(#id)")
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public void archive(UUID id) {
        UUID actorEmployeeId = currentEmployeeId();

        WriteTransactions.execute(transactionManager, () -> {
            archiveLocked(id, actorEmployeeId);
            return null;
        });
    }

    private void archiveLocked(UUID id, UUID actorEmployeeId) {
        ProjectTask task = projectTaskRepository.findByIdForUpdate(id)
                .orElseThrow(() -> new ProjectTaskNotFoundException(id));

        if (task.getArchivedAt() != null) {
            throw new TaskArchivedException(id);
        }

        if (projectTaskRepository.countByParentTaskId(id) > 0) {
            throw new TaskHasChildrenException(id);
        }

        task.setArchivedAt(now());
        ProjectTask saved = projectTaskRepository.save(task);

        taskActivityService.record(
                saved.getId(),
                actorEmployeeId,
                ACTION_ARCHIVED,
                payload("archivedAt", saved.getArchivedAt())
        );
    }

    @Override
    @PreAuthorize("@projectAccess.canViewTask(#id)")
    public List<ProjectTaskResponseDto> findChildren(UUID id) {
        ProjectTask parent = findById(id);
        String projectCode = requireProject(parent.getProjectId()).getCode();

        List<ProjectTask> children = projectTaskRepository.findAllByParentTaskId(id)
                .stream()
                .sorted(Comparator.comparing(ProjectTask::getBoardPosition))
                .toList();
        TaskResponseLookups lookups = loadLookups(children);

        return children.stream()
                .map(child -> toResponseDto(child, projectCode, lookups))
                .toList();
    }

    @Override
    @PreAuthorize("@projectAccess.canEditTask(#id)")
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public ProjectTaskResponseDto changeParent(UUID id, TaskParentUpdateRequestDto request) {
        UUID actorEmployeeId = currentEmployeeId();

        return WriteTransactions.execute(
                transactionManager,
                () -> changeParentLocked(id, request, actorEmployeeId)
        );
    }

    private ProjectTaskResponseDto changeParentLocked(
            UUID id,
            TaskParentUpdateRequestDto request,
            UUID actorEmployeeId
    ) {
        ProjectTask task = projectTaskRepository.findByIdForUpdate(id)
                .orElseThrow(() -> new ProjectTaskNotFoundException(id));

        if (task.getArchivedAt() != null) {
            throw new TaskArchivedException(id);
        }

        requireExpectedVersion(request.getExpectedVersion(), task);

        UUID previousParentId = task.getParentTaskId();

        if (Objects.equals(previousParentId, request.getParentTaskId())) {
            return toResponseDto(task, requireProject(task.getProjectId()).getCode());
        }

        if (request.getParentTaskId() != null) {
            validateParent(
                    task.getProjectId(),
                    requireTaskType(task.getTaskTypeId()),
                    request.getParentTaskId(),
                    task.getId()
            );
        }

        task.setParentTaskId(request.getParentTaskId());
        ProjectTask saved = projectTaskRepository.save(task);

        taskActivityService.record(
                saved.getId(),
                actorEmployeeId,
                ACTION_PARENT_CHANGED,
                payload("previousParentTaskId", previousParentId, "parentTaskId", saved.getParentTaskId())
        );

        return toResponseDto(saved, requireProject(saved.getProjectId()).getCode());
    }

    @Override
    @PreAuthorize("@projectAccess.canEditTask(#id)")
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public ProjectTaskResponseDto move(UUID id, TaskBoardPositionUpdateRequestDto request) {
        UUID actorEmployeeId = currentEmployeeId();

        return WriteTransactions.execute(transactionManager, () -> moveLocked(id, request, actorEmployeeId));
    }

    private ProjectTaskResponseDto moveLocked(
            UUID id,
            TaskBoardPositionUpdateRequestDto request,
            UUID actorEmployeeId
    ) {
        ProjectTask task = projectTaskRepository.findByIdForUpdate(id)
                .orElseThrow(() -> new ProjectTaskNotFoundException(id));

        if (task.getArchivedAt() != null) {
            throw new TaskArchivedException(id);
        }

        requireExpectedVersion(request.getExpectedVersion(), task);

        BoardColumn targetColumn = requireColumn(task.getProjectId(), request.getTargetColumnId());
        rejectBlockedCompletion(task, targetColumn);

        ProjectTask beforeTask = requireNeighbour(request.getBeforeTaskId(), targetColumn.getId(), id);
        ProjectTask afterTask = requireNeighbour(request.getAfterTaskId(), targetColumn.getId(), id);

        if (beforeTask != null && afterTask != null
                && beforeTask.getBoardPosition().compareTo(afterTask.getBoardPosition()) >= 0) {
            renumberColumn(targetColumn.getId());
            beforeTask = requireNeighbour(request.getBeforeTaskId(), targetColumn.getId(), id);
            afterTask = requireNeighbour(request.getAfterTaskId(), targetColumn.getId(), id);
        }

        BigDecimal newPosition = calculatePosition(targetColumn.getId(), beforeTask, afterTask);

        UUID previousColumnId = task.getColumnId();
        OffsetDateTime previousCompletedAt = task.getCompletedAt();

        task.setColumnId(targetColumn.getId());
        task.setBoardPosition(newPosition);

        if (!previousColumnId.equals(targetColumn.getId())) {
            applyCompletionState(task, targetColumn);
        }

        ProjectTask saved = projectTaskRepository.save(task);

        taskActivityService.record(
                saved.getId(),
                actorEmployeeId,
                ACTION_MOVED,
                payload(
                        "previousColumnId", previousColumnId,
                        "columnId", saved.getColumnId(),
                        "boardPosition", saved.getBoardPosition()
                )
        );

        emitCompletionEvents(saved, previousColumnId, previousCompletedAt);

        return toResponseDto(saved, requireProject(saved.getProjectId()).getCode());
    }

    private void requireExpectedVersion(Long expectedVersion, ProjectTask task) {
        if (expectedVersion == null) {
            throw new IllegalArgumentException("expectedVersion is required");
        }
        if (!expectedVersion.equals(task.getVersion())) {
            throw new ObjectOptimisticLockingFailureException(ProjectTask.class, task.getId());
        }
    }

    private ProjectTask findById(UUID id) {
        return projectTaskRepository.findById(id)
                .orElseThrow(() -> new ProjectTaskNotFoundException(id));
    }

    private Project requireProject(UUID projectId) {
        return projectRepository.findById(projectId)
                .orElseThrow(() -> new ProjectNotFoundException(projectId));
    }

    private TaskType requireTaskType(UUID id) {
        return taskTypeRepository.findById(id)
                .orElseThrow(() -> new TaskTypeNotFoundException(id));
    }

    private TaskType requireActiveTaskType(UUID id) {
        TaskType taskType = requireTaskType(id);

        if (!Boolean.TRUE.equals(taskType.getActive())) {
            throw new TaskTypeInactiveException(id);
        }

        return taskType;
    }

    private BoardColumn requireColumn(UUID projectId, UUID columnId) {
        BoardColumn column = boardColumnRepository.findById(columnId)
                .orElseThrow(() -> new BoardColumnNotFoundException(columnId));

        ProjectBoard board = projectBoardRepository.findById(column.getBoardId())
                .orElseThrow(() -> new BoardColumnNotFoundException(columnId));

        if (!projectId.equals(board.getProjectId())) {
            throw new BoardColumnNotFoundException(columnId);
        }

        return column;
    }

    private ProjectTask requireNeighbour(UUID taskId, UUID columnId, UUID movedTaskId) {
        if (taskId == null || taskId.equals(movedTaskId)) {
            return null;
        }

        ProjectTask neighbour = findById(taskId);

        if (!columnId.equals(neighbour.getColumnId())) {
            throw new BoardColumnNotFoundException(columnId);
        }

        return neighbour;
    }

    private void validateParent(UUID projectId, TaskType childType, UUID parentTaskId, UUID taskId) {
        if (parentTaskId.equals(taskId)) {
            throw new TaskHierarchyCycleException();
        }

        ProjectTask parent = findById(parentTaskId);

        if (!projectId.equals(parent.getProjectId())) {
            throw new CrossProjectParentException();
        }

        String parentTypeCode = normalizeTypeCode(requireTaskType(parent.getTaskTypeId()).getCode());

        if (!ALLOWED_CHILDREN.getOrDefault(parentTypeCode, Set.of()).contains(normalizeTypeCode(childType.getCode()))) {
            throw new InvalidParentTaskTypeException(parentTypeCode, childType.getCode());
        }

        if (taskId != null) {
            UUID ancestorId = parent.getParentTaskId();
            Set<UUID> visited = new LinkedHashSet<>();

            while (ancestorId != null) {
                if (ancestorId.equals(taskId)) {
                    throw new TaskHierarchyCycleException();
                }

                if (!visited.add(ancestorId)) {
                    throw new TaskHierarchyCycleException();
                }

                ancestorId = projectTaskRepository.findById(ancestorId)
                        .map(ProjectTask::getParentTaskId)
                        .orElse(null);
            }
        }
    }

    private void validateChildrenTypes(ProjectTask task, TaskType newType) {
        List<ProjectTask> children = projectTaskRepository.findAllByParentTaskId(task.getId());

        if (children.isEmpty()) {
            return;
        }

        Set<String> allowedChildren = ALLOWED_CHILDREN.getOrDefault(normalizeTypeCode(newType.getCode()), Set.of());

        Set<UUID> childTypeIds = children.stream()
                .map(ProjectTask::getTaskTypeId)
                .collect(Collectors.toCollection(LinkedHashSet::new));

        Map<UUID, String> childTypeCodes = taskTypeRepository.findAllById(childTypeIds).stream()
                .collect(Collectors.toMap(TaskType::getId, TaskType::getCode));

        for (ProjectTask child : children) {
            String childTypeCode = childTypeCodes.get(child.getTaskTypeId());

            if (childTypeCode == null || !allowedChildren.contains(normalizeTypeCode(childTypeCode))) {
                throw new InvalidParentTaskTypeException(newType.getCode(), childTypeCode);
            }
        }
    }

    private void applyColumnChange(ProjectTask task, BoardColumn column) {
        task.setColumnId(column.getId());
        task.setBoardPosition(nextPosition(column.getId()));
        applyCompletionState(task, column);
    }

    private void applyCompletionState(ProjectTask task, BoardColumn column) {
        if (Boolean.TRUE.equals(column.getIsTerminal())) {
            if (task.getCompletedAt() == null) {
                task.setCompletedAt(now());
            }
        } else {
            task.setCompletedAt(null);
        }
    }

    private void rejectBlockedCompletion(ProjectTask task, BoardColumn column) {
        if (Boolean.TRUE.equals(column.getIsTerminal()) && isBlocked(task)) {
            throw new TaskBlockedException();
        }
    }

    private void emitCompletionEvents(ProjectTask task, UUID previousColumnId, OffsetDateTime previousCompletedAt) {
        boolean wasCompleted = previousCompletedAt != null;
        boolean isCompleted = task.getCompletedAt() != null;

        if (!wasCompleted && isCompleted) {
            saveCompletedEvent(task, previousColumnId);
        } else if (wasCompleted && !isCompleted) {
            outboxEventService.saveEvent(
                    task.getId(),
                    EventConstants.AGGREGATE_PROJECT_TASK,
                    EventConstants.PROJECT_TASK_REOPENED,
                    EventConstants.DEFAULT_EVENT_VERSION,
                    payload(
                            "taskId", task.getId(),
                            "projectId", task.getProjectId(),
                            "previousColumnId", previousColumnId,
                            "columnId", task.getColumnId(),
                            "employeeIds", assigneeEmployeeIds(task.getId())
                    )
            );
        }
    }

    private void saveCompletedEvent(ProjectTask task, UUID previousColumnId) {
        List<UUID> employeeIds = assigneeEmployeeIds(task.getId());
        outboxEventService.saveEvent(
                task.getId(),
                EventConstants.AGGREGATE_PROJECT_TASK,
                EventConstants.PROJECT_TASK_COMPLETED,
                EventConstants.DEFAULT_EVENT_VERSION,
                payload(
                        "taskId", task.getId(),
                        "projectId", task.getProjectId(),
                        "taskNumber", task.getTaskNumber(),
                        "previousColumnId", previousColumnId,
                        "columnId", task.getColumnId(),
                        "completedAt", task.getCompletedAt(),
                        "employeeId", employeeIds.isEmpty() ? null : employeeIds.get(0),
                        "employeeIds", employeeIds
                )
        );
    }

    private List<UUID> assigneeEmployeeIds(UUID taskId) {
        List<UUID> assignmentIds = taskAssigneeRepository.findAllByTaskIdAndUnassignedAtIsNull(taskId)
                .stream()
                .map(TaskAssignee::getAssignmentId)
                .toList();
        if (assignmentIds.isEmpty()) {
            return List.of();
        }
        return projectAssignmentRepository.findAllById(assignmentIds).stream()
                .map(ProjectAssignment::getEmployeeId)
                .filter(Objects::nonNull)
                .distinct()
                .toList();
    }

    private BigDecimal nextPosition(UUID columnId) {
        BigDecimal max = projectTaskRepository.findMaxBoardPosition(columnId);

        return (max == null ? BigDecimal.ZERO : max).add(POSITION_STEP);
    }

    private BigDecimal calculatePosition(UUID columnId, ProjectTask beforeTask, ProjectTask afterTask) {
        if (beforeTask != null && afterTask != null) {
            BigDecimal candidate = beforeTask.getBoardPosition()
                    .add(afterTask.getBoardPosition())
                    .divide(BigDecimal.valueOf(2), 15, RoundingMode.HALF_UP);

            if (candidate.subtract(beforeTask.getBoardPosition()).compareTo(MIN_POSITION_GAP) > 0
                    && afterTask.getBoardPosition().subtract(candidate).compareTo(MIN_POSITION_GAP) > 0) {
                return candidate;
            }

            renumberColumn(columnId);

            return findById(beforeTask.getId()).getBoardPosition()
                    .add(findById(afterTask.getId()).getBoardPosition())
                    .divide(BigDecimal.valueOf(2), 15, RoundingMode.HALF_UP);
        }

        if (afterTask != null) {
            if (afterTask.getBoardPosition().compareTo(MIN_POSITION_GAP) > 0) {
                return afterTask.getBoardPosition().divide(BigDecimal.valueOf(2), 15, RoundingMode.HALF_UP);
            }

            renumberColumn(columnId);

            return findById(afterTask.getId()).getBoardPosition()
                    .divide(BigDecimal.valueOf(2), 15, RoundingMode.HALF_UP);
        }

        if (beforeTask != null) {
            return beforeTask.getBoardPosition().add(POSITION_STEP);
        }

        return nextPosition(columnId);
    }

    private void renumberColumn(UUID columnId) {
        List<ProjectTask> tasks = projectTaskRepository.findAllByColumnIdOrderByBoardPositionAsc(columnId);

        BigDecimal position = POSITION_STEP;

        for (ProjectTask task : tasks) {
            task.setBoardPosition(position);
            position = position.add(POSITION_STEP);
        }

        projectTaskRepository.saveAll(tasks);
    }

    private ProjectTaskResponseDto toResponseDto(ProjectTask task, String projectCode) {
        return toResponseDto(task, projectCode, loadLookups(List.of(task)));
    }

    private ProjectTaskResponseDto toResponseDto(
            ProjectTask task,
            String projectCode,
            TaskResponseLookups lookups
    ) {
        ProjectTaskResponseDto response = projectTaskMapper.toResponseDto(task);

        response.setKey(projectCode + "-" + task.getTaskNumber());
        response.setType(lookups.typeCodes.get(task.getTaskTypeId()));
        response.setStatus(lookups.columnCodes.get(task.getColumnId()));
        response.setAssignees(
                lookups.assigneesByTaskId.getOrDefault(task.getId(), List.of()).stream()
                        .map(taskAssigneeMapper::toResponseDto)
                        .toList()
        );
        response.setChildrenCount(lookups.childrenCount.getOrDefault(task.getId(), 0L));
        response.setCompletedChildrenCount(lookups.completedChildrenCount.getOrDefault(task.getId(), 0L));
        response.setBlocked(lookups.blocked.contains(task.getId()));

        return response;
    }

    private TaskResponseLookups loadLookups(List<ProjectTask> tasks) {
        if (tasks.isEmpty()) {
            return TaskResponseLookups.empty();
        }

        Set<UUID> ids = taskIds(tasks);

        return new TaskResponseLookups(
                resolveTypeCodes(tasks),
                resolveColumnCodes(tasks),
                resolveAssignees(tasks),
                ids.isEmpty() ? Map.of() : toCountMap(projectTaskRepository.countChildrenGroupedByParentId(ids)),
                ids.isEmpty() ? Map.of() : toCountMap(projectTaskRepository.countCompletedChildrenGroupedByParentId(ids)),
                resolveBlockedTasks(tasks)
        );
    }

    private Map<UUID, String> resolveTypeCodes(List<ProjectTask> tasks) {
        Set<UUID> typeIds = tasks.stream()
                .map(ProjectTask::getTaskTypeId)
                .filter(Objects::nonNull)
                .collect(Collectors.toCollection(LinkedHashSet::new));

        if (typeIds.isEmpty()) {
            return Map.of();
        }

        return taskTypeRepository.findAllById(typeIds).stream()
                .collect(Collectors.toMap(TaskType::getId, TaskType::getCode));
    }

    private Map<UUID, String> resolveColumnCodes(List<ProjectTask> tasks) {
        Set<UUID> columnIds = tasks.stream()
                .map(ProjectTask::getColumnId)
                .filter(Objects::nonNull)
                .collect(Collectors.toCollection(LinkedHashSet::new));

        if (columnIds.isEmpty()) {
            return Map.of();
        }

        return boardColumnRepository.findAllById(columnIds).stream()
                .collect(Collectors.toMap(BoardColumn::getId, BoardColumn::getCode));
    }

    private Map<UUID, List<TaskAssignee>> resolveAssignees(List<ProjectTask> tasks) {
        Set<UUID> ids = taskIds(tasks);
        if (ids.isEmpty()) {
            return Map.of();
        }

        return taskAssigneeRepository.findAllByTaskIdInAndUnassignedAtIsNull(ids).stream()
                .collect(Collectors.groupingBy(TaskAssignee::getTaskId));
    }

    private Set<UUID> resolveBlockedTasks(List<ProjectTask> tasks) {
        if (tasks.isEmpty()) {
            return Set.of();
        }

        List<TaskRelation> blockers = taskRelationRepository
                .findAllByTargetTaskIdInAndRelationType(taskIds(tasks), TaskRelationType.BLOCKS);

        if (blockers.isEmpty()) {
            return Set.of();
        }

        Set<UUID> sourceIds = blockers.stream()
                .map(TaskRelation::getSourceTaskId)
                .collect(Collectors.toCollection(LinkedHashSet::new));

        Map<UUID, ProjectTask> sources = projectTaskRepository.findAllById(sourceIds).stream()
                .collect(Collectors.toMap(ProjectTask::getId, Function.identity(), (first, second) -> first));

        Set<UUID> blocked = new HashSet<>();
        for (TaskRelation relation : blockers) {
            ProjectTask source = sources.get(relation.getSourceTaskId());
            if (source != null && source.getCompletedAt() == null) {
                blocked.add(relation.getTargetTaskId());
            }
        }

        return blocked;
    }

    private boolean isBlocked(ProjectTask task) {
        return resolveBlockedTasks(List.of(task)).contains(task.getId());
    }

    private Set<UUID> taskIds(List<ProjectTask> tasks) {
        return tasks.stream()
                .map(ProjectTask::getId)
                .filter(Objects::nonNull)
                .collect(Collectors.toCollection(LinkedHashSet::new));
    }

    private Map<UUID, Long> toCountMap(List<Object[]> rows) {
        if (rows == null || rows.isEmpty()) {
            return Map.of();
        }

        Map<UUID, Long> counts = new HashMap<>();
        for (Object[] row : rows) {
            counts.put((UUID) row[0], (Long) row[1]);
        }
        return counts;
    }

    private record TaskResponseLookups(
            Map<UUID, String> typeCodes,
            Map<UUID, String> columnCodes,
            Map<UUID, List<TaskAssignee>> assigneesByTaskId,
            Map<UUID, Long> childrenCount,
            Map<UUID, Long> completedChildrenCount,
            Set<UUID> blocked
    ) {
        private static TaskResponseLookups empty() {
            return new TaskResponseLookups(Map.of(), Map.of(), Map.of(), Map.of(), Map.of(), Set.of());
        }
    }

    private UUID currentEmployeeId() {
        return employeeDirectoryService.getCurrentEmployee().getEmployeeId();
    }

    private String normalizeTypeCode(String code) {
        return code == null ? null : code.trim().toUpperCase(Locale.ROOT);
    }

    private OffsetDateTime now() {
        return OffsetDateTime.now(ZoneOffset.UTC);
    }

    private Map<String, Object> payload(Object... values) {
        Map<String, Object> payload = new LinkedHashMap<>();

        for (int index = 0; index + 1 < values.length; index += 2) {
            payload.put(String.valueOf(values[index]), values[index + 1]);
        }

        return payload;
    }

    private void addChange(Map<String, Object> changes, String field, Object current, Object requested) {
        if (requested != null && !Objects.equals(current, requested)) {
            changes.put(field, current);
        }
    }
}

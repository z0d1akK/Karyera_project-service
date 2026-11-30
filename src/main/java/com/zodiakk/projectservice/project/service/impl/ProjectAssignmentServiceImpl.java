package com.zodiakk.projectservice.project.service.impl;

import com.zodiakk.projectservice.common.constants.EventConstants;
import com.zodiakk.projectservice.common.dto.EmployeeReferenceDto;
import com.zodiakk.projectservice.common.dto.PageRequestDto;
import com.zodiakk.projectservice.integration.exception.EmployeeReferenceInactiveException;
import com.zodiakk.projectservice.integration.service.EmployeeDirectoryService;
import com.zodiakk.projectservice.outbox.service.OutboxEventService;
import com.zodiakk.projectservice.project.dto.request.action.ProjectAssignmentEndRequestDto;
import com.zodiakk.projectservice.project.dto.request.create.ProjectAssignmentCreateRequestDto;
import com.zodiakk.projectservice.project.dto.request.filter.ProjectAssignmentFilterDto;
import com.zodiakk.projectservice.project.dto.request.update.ProjectAssignmentUpdateRequestDto;
import com.zodiakk.projectservice.project.dto.response.ProjectAssignmentResponseDto;
import com.zodiakk.projectservice.project.entity.ProjectAssignment;
import com.zodiakk.projectservice.project.entity.ProjectRole;
import com.zodiakk.projectservice.project.exception.assignment.InvalidAllocationPercentException;
import com.zodiakk.projectservice.project.exception.assignment.InvalidAssignmentDatesException;
import com.zodiakk.projectservice.project.exception.assignment.ProjectAssignmentAlreadyEndedException;
import com.zodiakk.projectservice.project.exception.assignment.ProjectAssignmentAlreadyExistsException;
import com.zodiakk.projectservice.project.exception.assignment.ProjectAssignmentNotFoundException;
import com.zodiakk.projectservice.project.exception.project.ProjectNotFoundException;
import com.zodiakk.projectservice.project.exception.projectrole.ProjectRoleInactiveException;
import com.zodiakk.projectservice.project.exception.projectrole.ProjectRoleNotFoundException;
import com.zodiakk.projectservice.project.mapper.ProjectAssignmentMapper;
import com.zodiakk.projectservice.project.repository.ProjectAssignmentRepository;
import com.zodiakk.projectservice.project.repository.ProjectRepository;
import com.zodiakk.projectservice.project.repository.ProjectRoleRepository;
import com.zodiakk.projectservice.project.repository.specification.projectAssignment.ProjectAssignmentPageableFactory;
import com.zodiakk.projectservice.project.repository.specification.projectAssignment.ProjectAssignmentSpecification;
import com.zodiakk.projectservice.project.service.ProjectAssignmentService;
import com.zodiakk.projectservice.security.access.ProjectAccessService;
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
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;

@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class ProjectAssignmentServiceImpl implements ProjectAssignmentService {

    private static final BigDecimal MAX_ALLOCATION = BigDecimal.valueOf(100);

    private final ProjectAssignmentRepository projectAssignmentRepository;

    private final ProjectRepository projectRepository;

    private final ProjectRoleRepository projectRoleRepository;

    private final ProjectAssignmentMapper projectAssignmentMapper;

    private final OutboxEventService outboxEventService;

    private final EmployeeDirectoryService employeeDirectoryService;

    private final ProjectAccessService projectAccessService;

    private PlatformTransactionManager transactionManager;

    @Autowired(required = false)
    public void setTransactionManager(PlatformTransactionManager transactionManager) {
        this.transactionManager = transactionManager;
    }

    @Override
    @PreAuthorize("isAuthenticated()")
    public Page<ProjectAssignmentResponseDto> findAll(
            ProjectAssignmentFilterDto filter,
            PageRequestDto pageRequest
    ) {
        if (filter.getProjectId() != null && !projectAccessService.canViewProject(filter.getProjectId())) {
            return Page.empty();
        }

        if (filter.getProjectId() == null && !projectAccessService.canViewAllProjects()) {
            UUID employeeId = employeeDirectoryService.getCurrentEmployee().getEmployeeId();
            filter.setEmployeeId(employeeId);
        }

        Pageable pageable = ProjectAssignmentPageableFactory.create(pageRequest);

        Page<ProjectAssignment> page = projectAssignmentRepository.findAll(
                ProjectAssignmentSpecification.filter(filter),
                pageable
        );

        Map<UUID, EmployeeReferenceDto> employees = employeeDirectoryService.resolveAll(
                page.getContent().stream()
                        .map(ProjectAssignment::getEmployeeId)
                        .collect(Collectors.toCollection(LinkedHashSet::new))
        );

        Map<UUID, ProjectRole> roles = projectRoleRepository.findAllById(
                        page.getContent().stream()
                                .map(ProjectAssignment::getProjectRoleId)
                                .collect(Collectors.toCollection(LinkedHashSet::new))
                ).stream()
                .collect(Collectors.toMap(ProjectRole::getId, Function.identity()));

        return page.map(assignment -> toResponseDto(assignment, employees, roles));
    }

    @Override
    @PreAuthorize("@projectAccess.canManageProjectMembers(#projectId)")
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public ProjectAssignmentResponseDto create(UUID projectId, ProjectAssignmentCreateRequestDto request) {
        request.setProjectId(projectId);

        if (!projectRepository.existsById(request.getProjectId())) {
            throw new ProjectNotFoundException(request.getProjectId());
        }

        ProjectRole role = requireActiveRole(request.getProjectRoleId());

        EmployeeReferenceDto employee = employeeDirectoryService.requireById(request.getEmployeeId());

        if (!Boolean.TRUE.equals(employee.getActive())) {
            throw new EmployeeReferenceInactiveException(request.getEmployeeId());
        }

        requireNoOverlap(request.getProjectId(), request.getEmployeeId(), request.getStartDate(), request.getEndDate(), null);
        validateDates(request.getStartDate(), request.getEndDate());
        validateAllocation(request.getAllocationPercent());

        ProjectRole persistRole = role;
        return WriteTransactions.execute(transactionManager, () -> {
            ProjectAssignment assignment = projectAssignmentMapper.toEntity(request);
            ProjectAssignment saved = projectAssignmentRepository.saveAndFlush(assignment);

            outboxEventService.saveEvent(
                    saved.getId(),
                    EventConstants.AGGREGATE_PROJECT_ASSIGNMENT,
                    EventConstants.PROJECT_ASSIGNMENT_CREATED,
                    EventConstants.DEFAULT_EVENT_VERSION,
                    assignmentPayload(saved)
            );

            return toResponseDto(
                    saved,
                    Map.of(employee.getEmployeeId(), employee),
                    Map.of(persistRole.getId(), persistRole)
            );
        });
    }

    @Override
    @PreAuthorize("@projectAccess.canManageAssignment(#id)")
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public ProjectAssignmentResponseDto update(UUID id, ProjectAssignmentUpdateRequestDto request) {
        ProjectAssignment assignment = findById(id);

        if (request.getExpectedVersion() == null) {
            throw new IllegalArgumentException("expectedVersion is required");
        }
        if (!request.getExpectedVersion().equals(assignment.getVersion())) {
            throw new ObjectOptimisticLockingFailureException(ProjectAssignment.class, assignment.getId());
        }

        if (assignment.getEndDate() != null && !assignment.getEndDate().isAfter(LocalDate.now())) {
            throw new ProjectAssignmentAlreadyEndedException(id);
        }

        ProjectRole role = assignment.getProjectRoleId() != null
                ? requireRole(assignment.getProjectRoleId())
                : null;

        if (request.getProjectRoleId() != null) {
            role = requireActiveRole(request.getProjectRoleId());
        }

        LocalDate startDate = request.getStartDate() != null
                ? request.getStartDate()
                : assignment.getStartDate();
        LocalDate endDate = request.getEndDate() != null
                ? request.getEndDate()
                : assignment.getEndDate();

        validateDates(startDate, endDate);
        requireNoOverlap(assignment.getProjectId(), assignment.getEmployeeId(), startDate, endDate, assignment.getId());
        validateAllocation(request.getAllocationPercent());

        ProjectRole persistRole = role;
        ProjectAssignment saved = WriteTransactions.execute(transactionManager, () -> {
            projectAssignmentMapper.updateEntity(request, assignment);
            ProjectAssignment persisted = projectAssignmentRepository.saveAndFlush(assignment);
            outboxEventService.saveEvent(
                    persisted.getId(),
                    EventConstants.AGGREGATE_PROJECT_ASSIGNMENT,
                    EventConstants.PROJECT_ASSIGNMENT_UPDATED,
                    EventConstants.DEFAULT_EVENT_VERSION,
                    assignmentPayload(persisted)
            );
            return persisted;
        });

        return toResponseDto(
                saved,
                employeeDirectoryService.resolveAll(List.of(saved.getEmployeeId())),
                persistRole != null ? Map.of(persistRole.getId(), persistRole) : Map.of()
        );
    }

    @Override
    @PreAuthorize("@projectAccess.canManageAssignment(#id)")
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public ProjectAssignmentResponseDto end(UUID id, ProjectAssignmentEndRequestDto request) {
        ProjectAssignment assignment = projectAssignmentRepository.findById(id)
                .or(() -> projectAssignmentRepository.findByIdForUpdate(id))
                .orElseThrow(() -> new ProjectAssignmentNotFoundException(id));

        if (request.getExpectedVersion() == null || !request.getExpectedVersion().equals(assignment.getVersion())) {
            throw new ObjectOptimisticLockingFailureException(ProjectAssignment.class, assignment.getId());
        }

        if (assignment.getEndDate() != null && !assignment.getEndDate().isAfter(LocalDate.now())) {
            return toResponseDto(
                    assignment,
                    employeeDirectoryService.resolveAll(List.of(assignment.getEmployeeId())),
                    Map.of()
            );
        }

        LocalDate endDate = request.getEndDate() != null
                ? request.getEndDate()
                : LocalDate.now();

        validateDates(assignment.getStartDate(), endDate);

        ProjectAssignment saved = WriteTransactions.execute(transactionManager, () -> {
            ProjectAssignment locked = projectAssignmentRepository.findByIdForUpdate(id)
                    .orElse(assignment);
            locked.setEndDate(endDate);
            ProjectAssignment persisted = projectAssignmentRepository.saveAndFlush(locked);

            outboxEventService.saveEvent(
                    persisted.getId(),
                    EventConstants.AGGREGATE_PROJECT_ASSIGNMENT,
                    EventConstants.PROJECT_ASSIGNMENT_ENDED,
                    EventConstants.DEFAULT_EVENT_VERSION,
                    assignmentPayload(persisted)
            );
            return persisted;
        });

        return toResponseDto(
                saved,
                employeeDirectoryService.resolveAll(List.of(saved.getEmployeeId())),
                Map.of()
        );
    }

    private ProjectAssignment findById(UUID id) {
        return projectAssignmentRepository.findById(id)
                .orElseThrow(() -> new ProjectAssignmentNotFoundException(id));
    }

    private ProjectRole requireRole(UUID id) {
        return projectRoleRepository.findById(id)
                .orElseThrow(() -> new ProjectRoleNotFoundException(id));
    }

    private ProjectRole requireActiveRole(UUID id) {
        ProjectRole role = requireRole(id);

        if (!Boolean.TRUE.equals(role.getActive())) {
            throw new ProjectRoleInactiveException(id);
        }

        return role;
    }

    private void requireNoOverlap(
            UUID projectId,
            UUID employeeId,
            LocalDate startDate,
            LocalDate endDate,
            UUID ignoredId
    ) {
        boolean overlaps = projectAssignmentRepository.findAllByEmployeeId(employeeId).stream()
                .filter(other -> projectId.equals(other.getProjectId()))
                .filter(other -> ignoredId == null || !ignoredId.equals(other.getId()))
                .anyMatch(other -> rangesOverlap(startDate, endDate, other.getStartDate(), other.getEndDate()));
        if (overlaps) {
            throw new ProjectAssignmentAlreadyExistsException(employeeId, projectId);
        }
    }

    private boolean rangesOverlap(LocalDate start, LocalDate end, LocalDate otherStart, LocalDate otherEnd) {
        LocalDate left = start == null ? LocalDate.MIN : start;
        LocalDate right = end == null ? LocalDate.MAX : end;
        LocalDate otherLeft = otherStart == null ? LocalDate.MIN : otherStart;
        LocalDate otherRight = otherEnd == null ? LocalDate.MAX : otherEnd;
        return !left.isAfter(otherRight) && !otherLeft.isAfter(right);
    }

    private void validateDates(LocalDate startDate, LocalDate endDate) {
        if (startDate != null && endDate != null && endDate.isBefore(startDate)) {
            throw new InvalidAssignmentDatesException();
        }
    }

    private void validateAllocation(BigDecimal allocationPercent) {
        if (allocationPercent == null) {
            return;
        }

        if (allocationPercent.compareTo(BigDecimal.ZERO) < 0
                || allocationPercent.compareTo(MAX_ALLOCATION) > 0) {
            throw new InvalidAllocationPercentException(allocationPercent);
        }
    }

    private ProjectAssignmentResponseDto toResponseDto(
            ProjectAssignment assignment,
            Map<UUID, EmployeeReferenceDto> employees,
            Map<UUID, ProjectRole> roles
    ) {
        ProjectAssignmentResponseDto response = projectAssignmentMapper.toResponseDto(assignment);

        EmployeeReferenceDto employee = employees.get(assignment.getEmployeeId());
        if (employee != null) {
            response.setEmployeeFullName(employee.getFullName());
        }

        ProjectRole role = roles.get(assignment.getProjectRoleId());
        if (role != null) {
            response.setProjectRoleName(role.getName());
        }

        return response;
    }

    private Map<String, Object> assignmentPayload(ProjectAssignment assignment) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("assignmentId", assignment.getId());
        payload.put("projectId", assignment.getProjectId());
        payload.put("employeeId", assignment.getEmployeeId());
        payload.put("projectRoleId", assignment.getProjectRoleId());
        payload.put("startDate", assignment.getStartDate());
        payload.put("endDate", assignment.getEndDate());
        payload.put("allocationPercent", assignment.getAllocationPercent());

        return payload;
    }
}

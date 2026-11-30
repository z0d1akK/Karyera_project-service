package com.zodiakk.projectservice.project.exception.assignment;

import com.zodiakk.projectservice.common.exception.BusinessException;
import com.zodiakk.projectservice.common.exception.ErrorMessages;

import java.util.UUID;

public class ProjectAssignmentAlreadyEndedException extends BusinessException {

    public ProjectAssignmentAlreadyEndedException(UUID id) {
        super(ErrorMessages.PROJECT_ASSIGNMENT_ALREADY_ENDED.formatted(id));
    }
}

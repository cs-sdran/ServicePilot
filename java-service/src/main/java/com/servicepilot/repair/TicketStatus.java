package com.servicepilot.repair;

public enum TicketStatus {
    OPEN, IN_PROGRESS, RESOLVED, CLOSED;

    boolean canMoveTo(TicketStatus next) {
        return switch (this) {
            case OPEN -> next == IN_PROGRESS;
            case IN_PROGRESS -> next == RESOLVED;
            case RESOLVED -> next == CLOSED;
            case CLOSED -> false;
        };
    }
}

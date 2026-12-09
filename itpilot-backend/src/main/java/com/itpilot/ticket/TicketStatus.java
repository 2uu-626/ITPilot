package com.itpilot.ticket;

import java.util.Set;

public enum TicketStatus {
    PENDING, IN_PROGRESS, RESOLVED, CLOSED;

    public String displayName() {
        return switch (this) {
            case PENDING -> "待处理";
            case IN_PROGRESS -> "处理中";
            case RESOLVED -> "已解决";
            case CLOSED -> "已关闭";
        };
    }

    public Set<TicketStatus> nextStatuses() {
        return switch (this) {
            case PENDING -> Set.of(IN_PROGRESS, CLOSED);
            case IN_PROGRESS -> Set.of(RESOLVED, CLOSED);
            case RESOLVED -> Set.of(IN_PROGRESS, CLOSED);
            case CLOSED -> Set.of();
        };
    }
}

package com.itpilot.ticket;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

public final class TicketRequests {
    private TicketRequests() {}

    public record Create(
            @NotBlank(message = "请输入工单标题")
            @Size(max = 120, message = "工单标题最多120字") String title,
            @NotBlank(message = "请输入故障描述")
            @Size(max = 4000, message = "故障描述最多4000字") String description,
            @NotNull(message = "请选择优先级") TicketPriority priority) {}

    public record UpdateStatus(@NotNull(message = "请选择状态") TicketStatus status) {}
}

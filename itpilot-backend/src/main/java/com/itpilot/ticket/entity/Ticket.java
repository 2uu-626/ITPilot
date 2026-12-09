package com.itpilot.ticket.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import com.itpilot.ticket.TicketPriority;
import com.itpilot.ticket.TicketStatus;
import java.time.OffsetDateTime;

@TableName("it_ticket")
public class Ticket {
    @TableId(type = IdType.AUTO)
    public Long id;
    public Long createdBy;
    public String title;
    public String description;
    public TicketPriority priority;
    public TicketStatus status;
    public OffsetDateTime createdAt;
    public OffsetDateTime updatedAt;
}

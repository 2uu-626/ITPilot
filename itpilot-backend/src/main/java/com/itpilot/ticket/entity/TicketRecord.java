package com.itpilot.ticket.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import com.itpilot.ticket.TicketStatus;
import java.time.OffsetDateTime;

@TableName("ticket_record")
public class TicketRecord {
    @TableId(type = IdType.AUTO)
    public Long id;
    public Long ticketId;
    public Long actorId;
    public TicketStatus previousStatus;
    public TicketStatus newStatus;
    public OffsetDateTime createdAt;
}

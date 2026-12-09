package com.itpilot.ticket.service;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.itpilot.ticket.TicketRequests;
import com.itpilot.ticket.TicketStatus;
import com.itpilot.ticket.TicketView;
import com.itpilot.ticket.entity.Ticket;
import com.itpilot.ticket.entity.TicketRecord;
import com.itpilot.ticket.mapper.TicketMapper;
import com.itpilot.ticket.mapper.TicketRecordMapper;
import java.time.OffsetDateTime;
import java.util.List;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

@Service
public class TicketService {
    private static final long DEMO_USER = 1L;
    private final TicketMapper tickets;
    private final TicketRecordMapper records;

    public TicketService(TicketMapper tickets, TicketRecordMapper records) {
        this.tickets = tickets;
        this.records = records;
    }

    @Transactional
    public Ticket create(TicketRequests.Create request) {
        var ticket = new Ticket();
        ticket.createdBy = DEMO_USER;
        ticket.title = request.title().strip();
        ticket.description = request.description().strip();
        ticket.priority = request.priority();
        ticket.status = TicketStatus.PENDING;
        ticket.createdAt = OffsetDateTime.now();
        ticket.updatedAt = ticket.createdAt;
        tickets.insert(ticket);
        record(ticket, null);
        return ticket;
    }

    public List<Ticket> list() {
        return tickets.selectList(new QueryWrapper<Ticket>().orderByDesc("created_at", "id"));
    }

    @Transactional(readOnly = true, isolation = org.springframework.transaction.annotation.Isolation.REPEATABLE_READ)
    public TicketView get(long id) {
        Ticket ticket = require(tickets.selectById(id));
        return new TicketView(ticket, records.selectList(new QueryWrapper<TicketRecord>()
                .eq("ticket_id", id).orderByAsc("id")));
    }

    @Transactional
    public Ticket updateStatus(long id, TicketStatus next) {
        // 更新与历史记录在同一事务中完成，行锁让并发请求按照实际状态依次校验。
        Ticket ticket = require(tickets.lockById(id));
        TicketStatus previous = ticket.status;
        if (previous == next) {
            return ticket;
        }
        if (!previous.nextStatuses().contains(next)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "当前状态不允许切换到该状态");
        }
        ticket.status = next;
        ticket.updatedAt = OffsetDateTime.now();
        tickets.updateById(ticket);
        record(ticket, previous);
        return ticket;
    }

    private Ticket require(Ticket ticket) {
        if (ticket == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "工单不存在");
        }
        return ticket;
    }

    private void record(Ticket ticket, TicketStatus previous) {
        var entry = new TicketRecord();
        entry.ticketId = ticket.id;
        entry.actorId = DEMO_USER;
        entry.previousStatus = previous;
        entry.newStatus = ticket.status;
        entry.createdAt = ticket.updatedAt;
        records.insert(entry);
    }
}

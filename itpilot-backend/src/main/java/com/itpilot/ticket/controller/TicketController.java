package com.itpilot.ticket.controller;

import com.itpilot.common.ApiResponse;
import com.itpilot.ticket.TicketRequests;
import com.itpilot.ticket.TicketView;
import com.itpilot.ticket.entity.Ticket;
import com.itpilot.ticket.service.TicketService;
import jakarta.validation.Valid;
import java.util.List;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/tickets")
public class TicketController {
    private final TicketService tickets;

    public TicketController(TicketService tickets) {
        this.tickets = tickets;
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    public ApiResponse<Ticket> create(@Valid @RequestBody TicketRequests.Create request) {
        return ApiResponse.ok(tickets.create(request));
    }

    @GetMapping
    public ApiResponse<List<Ticket>> list() {
        return ApiResponse.ok(tickets.list());
    }

    @GetMapping("/{id}")
    public ApiResponse<TicketView> get(@PathVariable long id) {
        return ApiResponse.ok(tickets.get(id));
    }

    @PatchMapping("/{id}/status")
    public ApiResponse<Ticket> updateStatus(@PathVariable long id, @Valid @RequestBody TicketRequests.UpdateStatus request) {
        return ApiResponse.ok(tickets.updateStatus(id, request.status()));
    }
}

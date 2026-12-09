package com.itpilot.ticket;

import com.itpilot.ticket.entity.Ticket;
import com.itpilot.ticket.entity.TicketRecord;
import java.util.List;

public record TicketView(Ticket ticket, List<TicketRecord> records) {}

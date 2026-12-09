package com.itpilot.ticket.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.itpilot.ticket.entity.Ticket;
import org.apache.ibatis.annotations.Select;

public interface TicketMapper extends BaseMapper<Ticket> {
    @Select("SELECT * FROM it_ticket WHERE id = #{id} FOR UPDATE")
    Ticket lockById(long id);
}

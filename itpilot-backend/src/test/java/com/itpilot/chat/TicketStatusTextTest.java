package com.itpilot.chat;

import static org.junit.jupiter.api.Assertions.assertEquals;
import org.junit.jupiter.api.Test;

class TicketStatusTextTest {
    @Test
    void correctsBusinessStatusEvenWhenSplitAcrossSseDeltas() {
        var view = new TicketStatusText(true);
        assertEquals("", view.append("| 当前状态 | 待确"));
        assertEquals("| 当前状态 | 待处理 (PENDING) |\n", view.append("认 (PENDING) |\n"));
        assertEquals("", view.finish());
    }

    @Test
    void leavesApprovalAndUnrelatedStatesIntact() {
        var view = new TicketStatusText(false);
        assertEquals("审批状态：待确认（PENDING）\n", view.append("审批状态：待确认（PENDING）\n"));
        assertEquals("外部流程处于待确认（PENDING）\n", view.append("外部流程处于待确认（PENDING）\n"));
    }
}

package com.itpilot.chat;

import java.util.regex.Pattern;

/** 按行校正工单业务字段中的状态标注，保留审批字段以及与工单无关的文本。 */
public final class TicketStatusText {
    private static final Pattern BUSINESS = Pattern.compile("工单(?:业务)?状态|业务状态|当前状态|\\|\\s*\\**状态");
    private static final Pattern APPROVAL = Pattern.compile("审批状态|人工确认状态|Agent状态");
    private static final Pattern PENDING = Pattern.compile("(?i)\\bPENDING\\b");
    private final boolean approved;
    private final StringBuilder waiting = new StringBuilder();

    public TicketStatusText(boolean approved) {
        this.approved = approved;
    }

    public String append(String delta) {
        waiting.append(delta);
        var visible = new StringBuilder();
        int newline;
        while ((newline = waiting.indexOf("\n")) >= 0) {
            visible.append(correct(waiting.substring(0, newline + 1)));
            waiting.delete(0, newline + 1);
        }
        // 长段落仍持续输出，保留尾部以处理跨SSE分片的状态码。
        if (waiting.length() > 192) {
            int boundary = waiting.length() - 96;
            if (Character.isLowSurrogate(waiting.charAt(boundary))) boundary--;
            visible.append(correct(waiting.substring(0, boundary)));
            waiting.delete(0, boundary);
        }
        return visible.toString();
    }

    public String finish() {
        String tail = correct(waiting.toString());
        waiting.setLength(0);
        return tail;
    }

    private String correct(String line) {
        if (!APPROVAL.matcher(line).find() && PENDING.matcher(line).find()
                && (approved || BUSINESS.matcher(line).find())) {
            return line.replace("待确认", "待处理");
        }
        return line;
    }
}

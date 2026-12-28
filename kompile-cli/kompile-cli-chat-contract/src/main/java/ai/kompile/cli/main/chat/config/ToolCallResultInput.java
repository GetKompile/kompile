/*
 * Copyright 2026 Kompile Inc.
 * Licensed under the Apache License, Version 2.0.
 */
package ai.kompile.cli.main.chat.config;

import java.util.List;

/** A tool result fed back to the provider as a follow-up message. */
public class ToolCallResultInput {
    public String callId;
    public String name;
    public String output;
    public boolean isError;
    public List<AttachmentInput> attachments;

    public ToolCallResultInput(String callId, String name, String output, boolean isError) {
        this(callId, name, output, isError, List.of());
    }

    public ToolCallResultInput(String callId, String name, String output, boolean isError,
                               List<AttachmentInput> attachments) {
        this.callId = callId;
        this.name = name;
        this.output = output;
        this.isError = isError;
        this.attachments = attachments != null && !attachments.isEmpty() ? List.copyOf(attachments) : List.of();
    }

    public boolean hasImageAttachments() {
        if (attachments == null || attachments.isEmpty()) return false;
        for (AttachmentInput att : attachments) {
            if (att != null && att.isImage() && att.base64Data() != null && !att.base64Data().isBlank()) {
                return true;
            }
        }
        return false;
    }
}

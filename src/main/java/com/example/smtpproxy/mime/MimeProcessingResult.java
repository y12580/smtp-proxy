package com.example.smtpproxy.mime;

import com.example.smtpproxy.audit.MailSnapshot;
import com.example.smtpproxy.storage.model.StoredAttachment;
import lombok.Data;

import java.util.List;

@Data
public class MimeProcessingResult {
    private final byte[] processedData;
    private final MailSnapshot snapshot;
    private final long originalSize;
    private final long processedSize;
    private final List<StoredAttachment> extractedAttachments;
    private final boolean attachmentsExtracted;
}

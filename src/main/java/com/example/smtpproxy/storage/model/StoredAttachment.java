package com.example.smtpproxy.storage.model;

import lombok.Data;

@Data
public class StoredAttachment {
    private final String filename;
    private final String contentType;
    private final long sizeBytes;
    private final String sha256;
    private final String storagePath;
    private final String downloadUrl;
}

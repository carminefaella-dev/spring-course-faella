package com.example.spring_course.camel.model;

import com.example.spring_course.kafka.model.ProductEventType;

import java.time.Instant;
import java.util.UUID;

public record ProductAuditRecord(
        UUID eventId,
        Long productId,
        ProductEventType eventType,
        Instant occurredAt
) {
}
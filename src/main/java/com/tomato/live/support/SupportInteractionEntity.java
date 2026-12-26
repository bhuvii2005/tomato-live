package com.tomato.live.support;

import com.fasterxml.jackson.annotation.JsonIgnore;
import jakarta.persistence.*;
import org.springframework.data.domain.Persistable;

import java.time.Instant;
import java.util.UUID;

@Entity
@Table(name = "support_interactions")
public class SupportInteractionEntity implements Persistable<UUID> {

    @Id
    private UUID id;

    @Column(name = "order_id")
    private UUID orderId;

    @Column(name = "user_id", nullable = false)
    private UUID userId;

    @Column(nullable = false, columnDefinition = "TEXT")
    private String question;

    @Column(nullable = false, columnDefinition = "TEXT")
    private String answer;

    @Column(name = "verified_status", length = 32)
    private String verifiedStatus;

    @Column(name = "delay_reason_code", nullable = false, length = 64)
    private String delayReasonCode;

    @Column(name = "delay_confidence", nullable = false)
    private double delayConfidence;

    @Column(name = "evidence_json", nullable = false, columnDefinition = "TEXT")
    private String evidenceJson;

    @Column(name = "tools_called_json", nullable = false, columnDefinition = "TEXT")
    private String toolsCalledJson;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt;

    @Transient
    private boolean isNewEntity = true;

    public SupportInteractionEntity() {}

    public UUID getId() { return id; }
    public void setId(UUID id) { this.id = id; }
    public UUID getOrderId() { return orderId; }
    public void setOrderId(UUID orderId) { this.orderId = orderId; }
    public UUID getUserId() { return userId; }
    public void setUserId(UUID userId) { this.userId = userId; }
    public String getQuestion() { return question; }
    public void setQuestion(String question) { this.question = question; }
    public String getAnswer() { return answer; }
    public void setAnswer(String answer) { this.answer = answer; }
    public String getVerifiedStatus() { return verifiedStatus; }
    public void setVerifiedStatus(String verifiedStatus) { this.verifiedStatus = verifiedStatus; }
    public String getDelayReasonCode() { return delayReasonCode; }
    public void setDelayReasonCode(String delayReasonCode) { this.delayReasonCode = delayReasonCode; }
    public double getDelayConfidence() { return delayConfidence; }
    public void setDelayConfidence(double delayConfidence) { this.delayConfidence = delayConfidence; }
    public String getEvidenceJson() { return evidenceJson; }
    public void setEvidenceJson(String evidenceJson) { this.evidenceJson = evidenceJson; }
    public String getToolsCalledJson() { return toolsCalledJson; }
    public void setToolsCalledJson(String toolsCalledJson) { this.toolsCalledJson = toolsCalledJson; }
    public Instant getCreatedAt() { return createdAt; }
    public void setCreatedAt(Instant createdAt) { this.createdAt = createdAt; }

    @Override
    @JsonIgnore
    public boolean isNew() { return isNewEntity; }

    @PostLoad
    @PostPersist
    void markNotNew() { this.isNewEntity = false; }
}

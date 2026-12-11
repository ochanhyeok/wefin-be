package com.solv.wefin.domain.trading.matching.outbox;

import java.time.OffsetDateTime;
import java.util.UUID;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;

/**
 * 체결 알림 outbox 행. 쓰기는 모두 {@link OrderMatchedOutboxRepository} 의 네이티브 쿼리로 하고, 엔티티는 읽기용이다.
 */
@Entity
@Table(name = "order_matched_outbox")
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class OrderMatchedOutbox {

	@Id
	@Column(name = "outbox_id")
	private Long outboxId;

	@Column(name = "event_id", nullable = false)
	private UUID eventId;

	@Column(name = "user_id", nullable = false)
	private UUID userId;

	@Column(name = "order_no", nullable = false)
	private UUID orderNo;

	@Column(name = "payload", columnDefinition = "JSONB", nullable = false, insertable = false, updatable = false)
	private String payload;

	@Enumerated(EnumType.STRING)
	@Column(nullable = false, length = 10)
	private OutboxStatus status;

	@Column(name = "attempt_count", nullable = false)
	private int attemptCount;

	@Column(name = "next_attempt_at", nullable = false, columnDefinition = "TIMESTAMPTZ")
	private OffsetDateTime nextAttemptAt;

	@Column(name = "created_at", nullable = false, columnDefinition = "TIMESTAMPTZ")
	private OffsetDateTime createdAt;

	@Column(name = "sent_at", columnDefinition = "TIMESTAMPTZ")
	private OffsetDateTime sentAt;
}

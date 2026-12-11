package com.solv.wefin.domain.trading.matching.outbox;

import java.util.ArrayList;
import java.util.List;

import org.springframework.messaging.simp.SimpMessagingTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectReader;

import lombok.extern.slf4j.Slf4j;

/**
 * PENDING outbox 행을 사용자 큐(/user/queue/orders)로 보낸다.
 *
 * <p>한 번 실행은 트랜잭션 하나다: 행을 잠그고(SKIP LOCKED) → 보내고 → SENT 로 바꾼 뒤 커밋한다.
 * 보낸 뒤 커밋 전에 서버가 죽으면 행이 PENDING 으로 남아 다음 실행에서 한 번 더 나간다(at-least-once).
 * 받는 쪽은 payload 의 eventId 로 중복을 거른다.</p>
 *
 * <p>접속하지 않은 사용자에게 보낸 메시지는 브로커가 저장하지 않고 버린다. 여기서 보장하는 범위는 "브로커까지 발행"이고,
 * 클라이언트는 재접속할 때 체결 내역 조회 API 로 화면을 맞춘다.</p>
 */
@Slf4j
@Component
public class OrderMatchedOutboxRelay {

	public static final int BATCH_SIZE = 100;
	public static final int MAX_ATTEMPTS = 8;
	static final String DESTINATION = "/queue/orders";

	private final OrderMatchedOutboxRepository outboxRepository;
	private final SimpMessagingTemplate messagingTemplate;
	private final TransactionTemplate transactionTemplate;
	/** 금액이 double 을 거치지 않도록 소수는 BigDecimal 로 읽는다 (10000000.01 이 1.000000001E7 로 바뀌지 않게) */
	private final ObjectReader payloadReader;

	public OrderMatchedOutboxRelay(OrderMatchedOutboxRepository outboxRepository, SimpMessagingTemplate messagingTemplate,
		TransactionTemplate transactionTemplate, ObjectMapper objectMapper) {
		this.outboxRepository = outboxRepository;
		this.messagingTemplate = messagingTemplate;
		this.transactionTemplate = transactionTemplate;
		this.payloadReader = objectMapper.reader().with(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS);
	}

	/** @return 이번 실행에서 보낸 건수 */
	public int relayOnce() {
		Integer sent = transactionTemplate.execute(status -> {
			List<OrderMatchedOutbox> rows = outboxRepository.lockPending(BATCH_SIZE);
			List<Long> sentIds = new ArrayList<>(rows.size());
			for (OrderMatchedOutbox row : rows) {
				if (send(row)) {
					sentIds.add(row.getOutboxId());
				} else {
					outboxRepository.markFailedAttempt(row.getOutboxId(), MAX_ATTEMPTS);
				}
			}
			if (!sentIds.isEmpty()) {
				outboxRepository.markSent(sentIds);
			}
			return sentIds.size();
		});
		return sent == null ? 0 : sent;
	}

	private boolean send(OrderMatchedOutbox row) {
		try {
			// 저장한 JSON 을 그대로 보낸다. 객체로 되돌렸다가 다시 직렬화하면 시각의 오프셋 표기 등이 바뀔 수 있다
			JsonNode body = payloadReader.readTree(row.getPayload());
			messagingTemplate.convertAndSendToUser(row.getUserId().toString(), DESTINATION, body);
			return true;
		} catch (Exception e) {
			if (row.getAttemptCount() + 1 >= MAX_ATTEMPTS) {
				log.error("체결 알림 발행 포기: outboxId={}, orderNo={}, attempts={}",
					row.getOutboxId(), row.getOrderNo(), row.getAttemptCount() + 1, e);
			} else {
				log.warn("체결 알림 발행 실패, 재시도 예정: outboxId={}, orderNo={}, attempts={}",
					row.getOutboxId(), row.getOrderNo(), row.getAttemptCount() + 1, e);
			}
			return false;
		}
	}
}

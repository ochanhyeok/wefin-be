package com.solv.wefin.domain.trading.matching.outbox;

import java.util.Objects;
import java.util.UUID;

import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.solv.wefin.domain.trading.matching.event.OrderMatchedEvent;
import com.solv.wefin.domain.trading.matching.event.OrderMatchedNotification;

import lombok.RequiredArgsConstructor;

/**
 * 체결 이벤트를 받아 같은 트랜잭션에서 outbox 에 한 줄을 남긴다. 실제 전송은 {@link OrderMatchedOutboxRelay} 가 한다.
 *
 * <p>{@code @EventListener} 는 발행한 스레드·트랜잭션 안에서 바로 실행된다. 체결과 outbox 기록이 함께 커밋되거나 함께 롤백된다.
 * 트랜잭션 밖에서 발행되면 MANDATORY 가 예외를 던진다. 조용히 알림을 잃는 대신 바로 드러나게 하려는 것이다
 * ({@code AFTER_COMMIT}·{@code BEFORE_COMMIT} 리스너는 트랜잭션이 없으면 호출되지 않고 넘어간다).</p>
 *
 * <p>여기서 예외가 나면 체결도 롤백된다. 지정가 매칭은 한 틱의 체결을 트랜잭션 하나로 묶으므로 같은 틱의 다른 체결까지 함께 롤백된다.
 * 그래서 이 메서드는 DB 조회 없이 이벤트 값만으로 INSERT 한 번만 한다(받을 사용자도 발행하는 쪽이 이미 가진 계좌에서 넘긴다).</p>
 */
@Component
@RequiredArgsConstructor
public class OrderMatchedOutboxWriter {

	private final OrderMatchedOutboxRepository outboxRepository;
	private final ObjectMapper objectMapper;

	@EventListener
	@Transactional(propagation = Propagation.MANDATORY)
	public void append(OrderMatchedEvent event) {
		UUID userId = Objects.requireNonNull(event.userId(), "체결 이벤트에 userId 가 없음");
		UUID eventId = UUID.randomUUID();
		String payload = toJson(OrderMatchedNotification.of(eventId, event));
		outboxRepository.append(eventId, userId, event.orderNo(), payload);
		// TODO: 채팅 알림 - 수익금 ±50만원 이상 매도 시 (별도 티켓)
	}

	private String toJson(OrderMatchedNotification notification) {
		try {
			return objectMapper.writeValueAsString(notification);
		} catch (JsonProcessingException e) {
			throw new IllegalStateException("체결 알림 직렬화 실패: orderNo=" + notification.orderNo(), e);
		}
	}
}

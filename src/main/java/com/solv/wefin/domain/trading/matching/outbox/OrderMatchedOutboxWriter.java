package com.solv.wefin.domain.trading.matching.outbox;

import java.util.UUID;

import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.solv.wefin.domain.trading.account.entity.VirtualAccount;
import com.solv.wefin.domain.trading.account.service.VirtualAccountService;
import com.solv.wefin.domain.trading.matching.event.OrderMatchedEvent;
import com.solv.wefin.domain.trading.matching.event.OrderMatchedNotification;
import com.solv.wefin.domain.trading.order.entity.Order;
import com.solv.wefin.domain.trading.order.repository.OrderRepository;
import com.solv.wefin.global.error.BusinessException;
import com.solv.wefin.global.error.ErrorCode;

import lombok.RequiredArgsConstructor;

/**
 * 체결 이벤트를 받아 같은 트랜잭션에서 outbox 에 한 줄을 남긴다. 실제 전송은 {@link OrderMatchedOutboxRelay} 가 한다.
 *
 * <p>{@code @EventListener} 는 발행한 스레드·트랜잭션 안에서 바로 실행된다. 체결과 outbox 기록이 함께 커밋되거나 함께 롤백된다.
 * 트랜잭션 밖에서 발행되면 MANDATORY 가 예외를 던진다. 조용히 알림을 잃는 대신 바로 드러나게 하려는 것이다
 * ({@code AFTER_COMMIT}·{@code BEFORE_COMMIT} 리스너는 트랜잭션이 없으면 호출되지 않고 넘어간다).</p>
 */
@Component
@RequiredArgsConstructor
public class OrderMatchedOutboxWriter {

	private final OrderMatchedOutboxRepository outboxRepository;
	private final OrderRepository orderRepository;
	private final VirtualAccountService virtualAccountService;
	private final ObjectMapper objectMapper;

	@EventListener
	@Transactional(propagation = Propagation.MANDATORY)
	public void append(OrderMatchedEvent event) {
		UUID eventId = UUID.randomUUID();
		UUID userId = resolveUserId(event.orderNo());
		String payload = toJson(OrderMatchedNotification.of(eventId, event));
		outboxRepository.append(eventId, userId, event.orderNo(), payload);
		// TODO: 채팅 알림 - 수익금 ±50만원 이상 매도 시 (별도 티켓)
	}

	/** orderNo → Order → 계좌 → userId. 체결 트랜잭션 안이라 주문과 계좌는 반드시 있다. */
	private UUID resolveUserId(UUID orderNo) {
		Order order = orderRepository.findByOrderNo(orderNo)
			.orElseThrow(() -> new BusinessException(ErrorCode.ORDER_NOT_FOUND));
		VirtualAccount account = virtualAccountService.getAccount(order.getVirtualAccountId());
		return account.getUserId();
	}

	private String toJson(OrderMatchedNotification notification) {
		try {
			return objectMapper.writeValueAsString(notification);
		} catch (JsonProcessingException e) {
			throw new IllegalStateException("체결 알림 직렬화 실패: orderNo=" + notification.orderNo(), e);
		}
	}
}

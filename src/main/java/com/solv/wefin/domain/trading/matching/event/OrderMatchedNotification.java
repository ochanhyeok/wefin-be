package com.solv.wefin.domain.trading.matching.event;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.UUID;

import com.solv.wefin.domain.trading.order.entity.OrderSide;
import com.solv.wefin.domain.trading.order.entity.OrderType;

/**
 * 사용자 큐(/user/queue/orders)로 보내는 체결 알림 본문.
 *
 * <p>outbox 릴레이는 at-least-once 라 같은 알림이 두 번 갈 수 있다. 받는 쪽은 {@code eventId} 로 중복을 거른다.
 * 나머지 필드는 outbox 도입 전 알림과 같다.</p>
 */
public record OrderMatchedNotification(
	UUID eventId,
	UUID orderNo,
	String stockCode,
	String stockName,
	OrderSide side,
	OrderType orderType,
	Integer quantity,
	BigDecimal price,
	BigDecimal fee,
	BigDecimal tax,
	BigDecimal realizedProfit,
	BigDecimal balance,
	OffsetDateTime matchedAt
) {
	public static OrderMatchedNotification of(UUID eventId, OrderMatchedEvent event) {
		return new OrderMatchedNotification(
			eventId,
			event.orderNo(),
			event.stockCode(),
			event.stockName(),
			event.side(),
			event.orderType(),
			event.quantity(),
			event.price(),
			event.fee(),
			event.tax(),
			event.realizedProfit(),
			event.balance(),
			event.matchedAt()
		);
	}
}

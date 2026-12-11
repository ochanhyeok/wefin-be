package com.solv.wefin.domain.trading.order.repository;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import com.solv.wefin.domain.trading.order.entity.Order;

import jakarta.persistence.LockModeType;

@Repository
public interface OrderRepository extends JpaRepository<Order, Long>, OrderRepositoryCustom {

	Optional<Order> findByOrderNo(UUID orderNo);

	@Lock(LockModeType.PESSIMISTIC_WRITE)
	@Query("SELECT o FROM Order o WHERE o.orderNo = :orderNo")
	Optional<Order> findByOrderNoForUpdate(@Param("orderNo") UUID orderNo);

	List<Order> findAllByVirtualAccountIdOrderByCreatedAtDesc(Long virtualAccountId);

	/**
	 * 매칭 엔진 전용: 이 가격에 체결될 수 있는 대기 지정가 주문 ID 를 오래된 순으로 고른다. 잠그지 않는다.
	 *
	 * <p>가격 조건을 SQL 에 넣어, 체결과 무관한 주문은 읽지도 잠그지도 않는다.
	 * 틱을 받은 뒤에 생성·정정된 주문(updated_at 이 수신 시각보다 늦은 주문)은 고르지 않는다. 매칭 큐가 밀리면
	 * 지난 틱의 가격으로 그 뒤에 낸 주문이 체결될 수 있기 때문이다.
	 * 체결은 ID 마다 {@link #lockForMatching} 으로 다시 잠그고 상태·가격을 확인한 뒤 한다.</p>
	 */
	@Query(value = """
			SELECT order_id FROM orders
			WHERE stock_id = :stockId AND order_type = 'LIMIT' AND status IN ('PENDING', 'PARTIAL')
			  AND ((side = 'BUY' AND request_price >= :price) OR (side = 'SELL' AND request_price <= :price))
			  AND updated_at <= :tickReceivedAt
			ORDER BY order_id
			""", nativeQuery = true)
	List<Long> findMatchableLimitOrderIds(@Param("stockId") Long stockId, @Param("price") BigDecimal price,
		@Param("tickReceivedAt") OffsetDateTime tickReceivedAt);

	/**
	 * 매칭 엔진 전용: 아직 대기 중인 주문 한 건을 잠근다. 다른 트랜잭션(사용자 취소·정정, 다른 서버의 매칭)이
	 * 잡고 있으면 기다리지 않고 빈 값을 돌려준다(SKIP LOCKED). 그 주문은 다음 틱에 다시 시도된다.
	 */
	@Query(value = """
			SELECT * FROM orders
			WHERE order_id = :orderId AND status IN ('PENDING', 'PARTIAL')
			FOR UPDATE SKIP LOCKED
			""", nativeQuery = true)
	Optional<Order> lockForMatching(@Param("orderId") Long orderId);
}

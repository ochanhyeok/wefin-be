package com.solv.wefin.domain.trading.matching.outbox;

import java.util.List;
import java.util.UUID;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

/**
 * 체결 알림 outbox. 시각 비교는 모두 DB 시계(now())로 한다. 서버마다 시계가 어긋나도 재시도·정리 판정이 흔들리지 않는다.
 */
public interface OrderMatchedOutboxRepository extends JpaRepository<OrderMatchedOutbox, Long> {

	/** 체결 트랜잭션 안에서 호출한다. 체결이 롤백되면 이 행도 함께 사라진다. */
	@Modifying
	@Query(value = """
			INSERT INTO order_matched_outbox (event_id, user_id, order_no, payload)
			VALUES (:eventId, :userId, :orderNo, CAST(:payload AS JSONB))
			""", nativeQuery = true)
	int append(@Param("eventId") UUID eventId, @Param("userId") UUID userId, @Param("orderNo") UUID orderNo,
		@Param("payload") String payload);

	/**
	 * 보낼 때가 된 PENDING 행을 오래된 순으로 잠근다.
	 *
	 * <p>SKIP LOCKED 라 서버가 여러 대여도 다른 릴레이가 잡은 행은 건너뛰고 나머지를 가져간다.
	 * 같은 행을 두 릴레이가 동시에 보내지 않는다. 잠금은 호출한 트랜잭션이 끝날 때 풀린다.</p>
	 */
	@Query(value = """
			SELECT * FROM order_matched_outbox
			WHERE status = 'PENDING' AND next_attempt_at <= now()
			ORDER BY outbox_id
			LIMIT :limit
			FOR UPDATE SKIP LOCKED
			""", nativeQuery = true)
	List<OrderMatchedOutbox> lockPending(@Param("limit") int limit);

	@Modifying
	@Query(value = """
			UPDATE order_matched_outbox SET status = 'SENT', sent_at = now(), attempt_count = attempt_count + 1
			WHERE outbox_id IN (:ids)
			""", nativeQuery = true)
	int markSent(@Param("ids") List<Long> outboxIds);

	/**
	 * 발행 실패. {@code maxAttempts} 번째 실패면 FAILED 로 멈추고, 아니면 2^시도횟수 초 뒤로 미룬다(최대 5분).
	 */
	@Modifying
	@Query(value = """
			UPDATE order_matched_outbox
			SET attempt_count = attempt_count + 1,
			    status = CASE WHEN attempt_count + 1 >= :maxAttempts THEN 'FAILED' ELSE 'PENDING' END,
			    next_attempt_at = now() + make_interval(secs => LEAST(power(2, attempt_count + 1), 300))
			WHERE outbox_id = :id
			""", nativeQuery = true)
	int markFailedAttempt(@Param("id") Long outboxId, @Param("maxAttempts") int maxAttempts);

	/** 보존 기간이 지난 SENT 행을 최대 {@code limit} 건 삭제한다. PENDING·FAILED 는 지우지 않는다. */
	@Modifying
	@Query(value = """
			DELETE FROM order_matched_outbox
			WHERE outbox_id IN (
			    SELECT outbox_id FROM order_matched_outbox
			    WHERE status = 'SENT' AND sent_at < now() - make_interval(days => :retentionDays)
			    LIMIT :limit
			)
			""", nativeQuery = true)
	int deleteSentBefore(@Param("retentionDays") int retentionDays, @Param("limit") int limit);
}

package com.solv.wefin.domain.trading.matching.outbox;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * 릴레이 폴링과 오래된 SENT 행 정리.
 *
 * <p>통합 테스트는 {@code trading.outbox.relay.enabled=false} 로 끄고 {@link OrderMatchedOutboxRelay#relayOnce()} 를 직접 부른다.
 * 폴링이 테스트 도중 끼어들면 "아직 안 보낸 상태"를 확인할 수 없다.</p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
@ConditionalOnProperty(name = "trading.outbox.relay.enabled", havingValue = "true", matchIfMissing = true)
public class OrderMatchedOutboxScheduler {

	static final int RETENTION_DAYS = 7;
	static final int DELETE_BATCH_SIZE = 1000;
	static final int MAX_DELETE_BATCHES_PER_RUN = 100;

	private final OrderMatchedOutboxRelay relay;
	private final OrderMatchedOutboxRepository outboxRepository;
	private final TransactionTemplate transactionTemplate;

	/** 대기 행이 남아 있으면(한 배치를 꽉 채웠으면) 바로 다음 배치를 이어서 보낸다. */
	@Scheduled(fixedDelayString = "${trading.outbox.relay.delay-ms:500}")
	public void relay() {
		try {
			while (relay.relayOnce() == OrderMatchedOutboxRelay.BATCH_SIZE) {
				// 계속
			}
		} catch (Exception e) {
			log.error("체결 알림 릴레이 실행 실패", e);
		}
	}

	@Scheduled(cron = "0 30 4 * * *", zone = "Asia/Seoul")
	public void purgeSent() {
		int total = 0;
		for (int i = 0; i < MAX_DELETE_BATCHES_PER_RUN; i++) {
			Integer deleted = transactionTemplate.execute(
				status -> outboxRepository.deleteSentBefore(RETENTION_DAYS, DELETE_BATCH_SIZE));
			int count = deleted == null ? 0 : deleted;
			total += count;
			if (count < DELETE_BATCH_SIZE) {
				break;
			}
		}
		if (total > 0) {
			log.info("[체결 알림 outbox 정리] 삭제 {}건", total);
		}
	}
}

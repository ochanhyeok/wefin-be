package com.solv.wefin.domain.trading.matching.service;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;

/**
 * 시세 수신 스레드와 매칭 처리를 나눈다.
 *
 * <p>예전에는 한국투자증권 WebSocket 수신 스레드가 매칭을 직접 호출해, 한 종목의 DB 작업이 끝날 때까지
 * 모든 종목의 시세 수신이 멈췄다. 지금은 수신 스레드는 큐에 넣기만 하고 바로 돌아간다.</p>
 *
 * <p>종목 코드로 워커를 고정한다(워커마다 스레드 1개). 같은 종목의 틱은 항상 같은 워커에서 들어온 순서대로 처리되고,
 * 다른 종목은 워커 수만큼 동시에 처리된다. 체결은 주문 단위 트랜잭션이라 종목이 다른 틱끼리 계좌 잠금 순서가 엇갈려도
 * 데드락이 나지 않는다({@link LimitOrderFillService}).</p>
 *
 * <p>큐가 가득 차면 틱을 버리고 WARN 로그와 누적 건수를 남긴다. 버린 틱의 가격에만 닿았던 주문은 그 가격으로 체결되지 않는다.
 * 수신 스레드를 막아 모든 종목 시세가 밀리는 것보다 낫다고 판단했다.</p>
 */
@Slf4j
@Component
public class LimitOrderMatchingDispatcher {

	private final LimitOrderMatchingService matchingService;
	private final ThreadPoolExecutor[] workers;
	private final AtomicLong dropped = new AtomicLong();

	public LimitOrderMatchingDispatcher(LimitOrderMatchingService matchingService,
		@Value("${trading.matching.workers:4}") int workerCount,
		@Value("${trading.matching.queue-capacity:10000}") int queueCapacity) {
		this.matchingService = matchingService;
		this.workers = new ThreadPoolExecutor[workerCount];
		for (int i = 0; i < workerCount; i++) {
			int index = i;
			workers[i] = new ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS,
				new ArrayBlockingQueue<>(queueCapacity),
				r -> {
					Thread t = new Thread(r, "limit-matching-" + index);
					t.setDaemon(true);
					return t;
				},
				new ThreadPoolExecutor.AbortPolicy());
		}
	}

	/** 수신 스레드에서 호출한다. 큐에 넣고 바로 돌아온다. */
	public void submit(String stockCode, BigDecimal price) {
		OffsetDateTime receivedAt = OffsetDateTime.now();   // 큐에서 기다린 시간과 상관없이 받은 시각 기준으로 체결 대상을 정한다
		try {
			workerFor(stockCode).execute(() -> run(stockCode, price, receivedAt));
		} catch (RejectedExecutionException e) {
			long total = dropped.incrementAndGet();
			log.warn("매칭 큐가 가득 차 틱을 버림: stockCode={}, price={}, 누적 {}건", stockCode, price, total);
		}
	}

	private void run(String stockCode, BigDecimal price, OffsetDateTime receivedAt) {
		try {
			matchingService.matchLimitOrders(stockCode, price, receivedAt);
		} catch (Exception e) {
			log.error("지정가 매칭 실패: stockCode={}", stockCode, e);
		}
	}

	ThreadPoolExecutor workerFor(String stockCode) {
		return workers[Math.floorMod(stockCode.hashCode(), workers.length)];
	}

	public long droppedCount() {
		return dropped.get();
	}

	@PreDestroy
	void shutdown() throws InterruptedException {
		for (ThreadPoolExecutor worker : workers) {
			worker.shutdown();
		}
		for (ThreadPoolExecutor worker : workers) {
			worker.awaitTermination(5, TimeUnit.SECONDS);
		}
	}
}

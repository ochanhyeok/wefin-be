package com.solv.wefin.domain.trading.matching.service;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.BDDMockito.*;
import static org.mockito.Mockito.mock;

import java.math.BigDecimal;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

class LimitOrderMatchingDispatcherTest {

	private final LimitOrderMatchingService matchingService = mock(LimitOrderMatchingService.class);
	private LimitOrderMatchingDispatcher dispatcher;

	@AfterEach
	void tearDown() throws InterruptedException {
		if (dispatcher != null) {
			dispatcher.shutdown();
		}
	}

	@Test
	void 수신_스레드는_매칭이_끝나기를_기다리지_않는다() throws Exception {
		dispatcher = new LimitOrderMatchingDispatcher(matchingService, 2, 100);
		CountDownLatch release = new CountDownLatch(1);
		CountDownLatch done = new CountDownLatch(1);
		given(matchingService.matchLimitOrders(anyString(), any(), any())).willAnswer(inv -> {
			release.await(5, TimeUnit.SECONDS);
			done.countDown();
			return null;
		});

		long start = System.nanoTime();
		dispatcher.submit("005930", BigDecimal.TEN);
		long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);

		assertThat(elapsedMs).isLessThan(100);
		release.countDown();
		assertThat(done.await(5, TimeUnit.SECONDS)).isTrue();
	}

	@Test
	void 같은_종목의_틱은_들어온_순서대로_처리한다() throws Exception {
		dispatcher = new LimitOrderMatchingDispatcher(matchingService, 4, 1000);
		List<BigDecimal> seen = new CopyOnWriteArrayList<>();
		CountDownLatch all = new CountDownLatch(200);
		given(matchingService.matchLimitOrders(eq("005930"), any(), any())).willAnswer(inv -> {
			seen.add(inv.getArgument(1));
			all.countDown();
			return null;
		});

		for (int i = 0; i < 200; i++) {
			dispatcher.submit("005930", BigDecimal.valueOf(i));
		}

		assertThat(all.await(5, TimeUnit.SECONDS)).isTrue();
		assertThat(seen).extracting(BigDecimal::intValue).isSorted().hasSize(200);
	}

	@Test
	void 한_종목이_느려도_다른_워커의_종목은_처리된다() throws Exception {
		dispatcher = new LimitOrderMatchingDispatcher(matchingService, 4, 100);
		String slow = "005930";
		String other = codeOnDifferentWorker(slow);
		CountDownLatch release = new CountDownLatch(1);
		CountDownLatch otherDone = new CountDownLatch(1);
		given(matchingService.matchLimitOrders(eq(slow), any(), any())).willAnswer(inv -> {
			release.await(5, TimeUnit.SECONDS);
			return null;
		});
		given(matchingService.matchLimitOrders(eq(other), any(), any())).willAnswer(inv -> {
			otherDone.countDown();
			return null;
		});

		dispatcher.submit(slow, BigDecimal.ONE);
		dispatcher.submit(other, BigDecimal.ONE);

		assertThat(otherDone.await(2, TimeUnit.SECONDS)).isTrue();
		release.countDown();
	}

	@Test
	void 큐가_가득_차면_틱을_버리고_수를_센다() throws Exception {
		dispatcher = new LimitOrderMatchingDispatcher(matchingService, 1, 2);
		CountDownLatch running = new CountDownLatch(1);
		CountDownLatch release = new CountDownLatch(1);
		given(matchingService.matchLimitOrders(anyString(), any(), any())).willAnswer(inv -> {
			running.countDown();
			release.await(5, TimeUnit.SECONDS);
			return null;
		});

		dispatcher.submit("005930", BigDecimal.ONE);       // 처리 중
		assertThat(running.await(2, TimeUnit.SECONDS)).isTrue();
		dispatcher.submit("005930", BigDecimal.ONE);       // 큐 1
		dispatcher.submit("005930", BigDecimal.ONE);       // 큐 2
		dispatcher.submit("005930", BigDecimal.ONE);       // 버림

		assertThat(dispatcher.droppedCount()).isEqualTo(1);
		release.countDown();
	}

	@Test
	void 매칭이_예외를_던져도_워커는_다음_틱을_처리한다() throws Exception {
		dispatcher = new LimitOrderMatchingDispatcher(matchingService, 1, 10);
		CountDownLatch second = new CountDownLatch(1);
		given(matchingService.matchLimitOrders(anyString(), any(), any()))
			.willThrow(new IllegalStateException("boom"))
			.willAnswer(inv -> {
				second.countDown();
				return null;
			});

		dispatcher.submit("005930", BigDecimal.ONE);
		dispatcher.submit("005930", BigDecimal.ONE);

		assertThat(second.await(2, TimeUnit.SECONDS)).isTrue();
	}

	private String codeOnDifferentWorker(String code) {
		for (int i = 0; i < 1000; i++) {
			String candidate = String.format("%06d", i);
			if (dispatcher.workerFor(candidate) != dispatcher.workerFor(code)) {
				return candidate;
			}
		}
		throw new IllegalStateException();
	}
}

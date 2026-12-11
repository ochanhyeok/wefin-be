package com.solv.wefin.benchmark;

import static org.mockito.ArgumentMatchers.*;
import static org.mockito.BDDMockito.*;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.UUID;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import com.solv.wefin.common.IntegrationTestBase;
import com.solv.wefin.domain.quest.service.QuestProgressService;
import com.solv.wefin.domain.trading.account.service.VirtualAccountService;
import com.solv.wefin.domain.trading.market.service.MarketService;
import com.solv.wefin.domain.trading.matching.service.LimitOrderMatchingService;
import com.solv.wefin.domain.trading.order.service.LimitOrderService;
import com.solv.wefin.domain.trading.order.service.OrderService;

/**
 * 지정가 매칭 구조 변경 전후 비교. 변경 전 코드는 git worktree 로 꺼내 이 파일을 그대로 복사해 돌린다.
 * 두 버전 모두에 있는 공개 메서드(matchLimitOrders, buyLimit, cancelOrder)만 쓴다.
 *
 * <p>실행: {@code MATCH_LABEL=after ./gradlew benchmark --tests '*LimitOrderMatchingBenchmarkTest'}
 * 결과는 build/benchmark-results/limit-matching.md 에 이어 붙는다.</p>
 */
@Tag("benchmark")
@SpringBootTest
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class LimitOrderMatchingBenchmarkTest extends IntegrationTestBase {

	private static final String STOCK_CODE = "005930";
	private static final BigDecimal TICK_PRICE = new BigDecimal("100000");
	private static final Path REPORT = Path.of("build/benchmark-results/limit-matching.md");
	private static final List<String> report = Collections.synchronizedList(new ArrayList<>());

	@Autowired
	private LimitOrderMatchingService matchingService;
	@Autowired
	private LimitOrderService limitOrderService;
	@Autowired
	private OrderService orderService;
	@Autowired
	private VirtualAccountService accountService;
	@Autowired
	private JdbcTemplate jdbcTemplate;

	@MockitoBean
	private MarketService marketPriceProvider;
	@MockitoBean
	private QuestProgressService questProgressService;

	private Long stockId;

	@BeforeEach
	void setUp() {
		given(marketPriceProvider.getCurrentPrice(anyString())).willReturn(TICK_PRICE);
		stockId = jdbcTemplate.queryForObject("SELECT stock_id FROM stock WHERE stock_code = ?", Long.class, STOCK_CODE);
	}

	@AfterEach
	void cleanUp() {
		jdbcTemplate.execute("DROP TRIGGER IF EXISTS bench_poison ON trade");
		jdbcTemplate.execute("DROP FUNCTION IF EXISTS bench_poison_fn()");
		jdbcTemplate.execute("DELETE FROM order_matched_outbox WHERE true");
		jdbcTemplate.execute("DELETE FROM cash_ledger");
		jdbcTemplate.execute("DELETE FROM trade");
		jdbcTemplate.execute("DELETE FROM orders");
		jdbcTemplate.execute("DELETE FROM portfolio");
		jdbcTemplate.execute("DELETE FROM virtual_account");
		jdbcTemplate.execute("DELETE FROM users WHERE email LIKE 'match-%'");
	}

	@AfterAll
	static void writeReport() throws IOException {
		Files.createDirectories(REPORT.getParent());
		String label = System.getenv().getOrDefault("MATCH_LABEL", "current");
		StringBuilder md = new StringBuilder("## 지정가 매칭 측정 (" + label + ")\n\n");
		report.stream().sorted().forEach(md::append);
		Files.writeString(REPORT, md.toString(), StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
		System.out.println(md);
	}

	/**
	 * 체결 가능한 주문 50건 중 1건이 체결 처리 도중 DB 오류를 낸다(트리거로 재현). 같은 가격 틱을 3번 보낸다.
	 */
	@Test
	void 이상_주문_한_건이_섞인_틱() {
		int orders = 50;
		List<Long> orderIds = new ArrayList<>();
		for (int i = 0; i < orders; i++) {
			orderIds.add(limitOrderService.buyLimit(createAccount(), stockId, 1, TICK_PRICE).order().getOrderId());
		}
		Long poison = orderIds.get(orders / 2);
		jdbcTemplate.execute("CREATE FUNCTION bench_poison_fn() RETURNS trigger AS $$ BEGIN "
			+ "IF NEW.order_id = " + poison + " THEN RAISE EXCEPTION 'poison order'; END IF; RETURN NEW; END $$ LANGUAGE plpgsql");
		jdbcTemplate.execute("CREATE TRIGGER bench_poison BEFORE INSERT ON trade FOR EACH ROW EXECUTE FUNCTION bench_poison_fn()");

		StringBuilder perTick = new StringBuilder();
		for (int tick = 1; tick <= 3; tick++) {
			String result;
			try {
				matchingService.matchLimitOrders(STOCK_CODE, TICK_PRICE);
				result = "정상 반환";
			} catch (Exception e) {
				result = "예외";
			}
			perTick.append(tick).append("번째: 체결 ").append(filledCount()).append("/").append(orders)
				.append(" (").append(result).append(") ");
		}
		report.add("- 이상 주문 1건 + 정상 49건, 같은 틱 3번: " + perTick + "\n");
	}

	/**
	 * 체결 가능한 주문 N건을 처리하는 틱이 도는 중에, 체결 조건과 무관한(가격이 먼) 다른 사용자의 주문을 취소한다.
	 * 틱이 orders 행 잠금을 쥔 것을 pg_locks 로 확인한 뒤 취소를 시작하고, 취소가 시작될 때 틱이 아직 돌고 있던 표본만 센다.
	 */
	@Test
	void 틱_처리_중_무관한_주문_취소() throws Exception {
		int matchable = 300;
		List<Long> tickMs = new ArrayList<>();
		List<Long> cancelMs = new ArrayList<>();
		int discarded = 0;
		ExecutorService pool = Executors.newSingleThreadExecutor();
		try {
			for (int round = 0; round < 6; round++) {
				for (int i = 0; i < matchable; i++) {
					limitOrderService.buyLimit(createAccount(), stockId, 1, TICK_PRICE);
				}
				Long other = createAccount();
				UUID far = limitOrderService.buyLimit(other, stockId, 1, new BigDecimal("50000")).order().getOrderNo();

				long tickStart = System.nanoTime();
				Future<?> tick = pool.submit(() -> match(STOCK_CODE));
				boolean overlapped = waitUntilMatchingHoldsOrderLock(tick);
				long cancelStart = System.nanoTime();
				overlapped &= !tick.isDone();
				orderService.cancelOrder(other, far);
				long cancel = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - cancelStart);
				tick.get(60, TimeUnit.SECONDS);
				long tickTook = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - tickStart);
				if (filledCount() != matchable) {
					throw new IllegalStateException("체결 수 불일치: " + filledCount());
				}
				if (round > 0 && overlapped) {   // 첫 회차는 워밍업
					cancelMs.add(cancel);
					tickMs.add(tickTook);
				} else if (round > 0) {
					discarded++;
				}
				cleanUp();
			}
		} finally {
			pool.shutdownNow();
		}
		report.add("- 체결 가능 " + matchable + "건 틱 처리 중 무관한 주문 취소 (틱이 잠금을 쥔 뒤 시작한 표본 " + cancelMs.size()
			+ "개, 겹치지 않아 뺀 표본 " + discarded + "개): 취소 소요 중앙값 " + median(cancelMs)
			+ "ms / 최대 " + Collections.max(cancelMs) + "ms, 틱 처리 중앙값 " + median(tickMs) + "ms\n");
	}

	/**
	 * 수신과 처리를 나눠 종목별 워커가 동시에 돈다고 가정한다. 계좌 10개가 두 종목에 지정가 매수를 걸어 두는데,
	 * 종목 A 는 계좌 1→10, 종목 B 는 10→1 순서로 주문이 쌓여 있다. 두 종목 틱을 latch 로 함께 출발시키고 20번 반복한다.
	 * 데드락은 두 버전 모두 PostgreSQL 통계(pg_stat_database.deadlocks)의 증가분으로 센다. 변경 후 코드는 체결 실패를
	 * 안에서 잡아 MatchResult.failed 로 돌려주므로, 호출자까지 올라온 예외 수만으로는 비교할 수 없다.
	 */
	@Test
	void 두_종목_틱_동시_처리() throws Exception {
		String otherCode = jdbcTemplate.queryForObject(
			"SELECT stock_code FROM stock WHERE stock_code <> ? ORDER BY stock_id LIMIT 1", String.class, STOCK_CODE);
		Long otherStockId = jdbcTemplate.queryForObject("SELECT stock_id FROM stock WHERE stock_code = ?", Long.class, otherCode);
		int rounds = 20;
		int accounts = 10;
		int tickExceptions = 0;
		int fillFailures = 0;
		int overlappedRounds = 0;
		long expected = 0;
		long deadlocksBefore = deadlocks();
		ExecutorService pool = Executors.newFixedThreadPool(2);
		try {
			for (int round = 0; round < rounds; round++) {
				List<Long> ids = new ArrayList<>();
				for (int i = 0; i < accounts; i++) {
					ids.add(createAccount());
				}
				for (Long id : ids) {
					limitOrderService.buyLimit(id, stockId, 1, TICK_PRICE);
				}
				for (int i = accounts - 1; i >= 0; i--) {
					limitOrderService.buyLimit(ids.get(i), otherStockId, 1, TICK_PRICE);
				}
				expected += accounts * 2L;
				CountDownLatch go = new CountDownLatch(1);
				long[][] spans = new long[2][2];
				List<Future<Object>> futures = new ArrayList<>();
				String[] codes = {STOCK_CODE, otherCode};
				for (int k = 0; k < 2; k++) {
					int idx = k;
					futures.add(pool.submit(() -> {
						go.await();
						spans[idx][0] = System.nanoTime();
						try {
							return match(codes[idx]);
						} finally {
							spans[idx][1] = System.nanoTime();
						}
					}));
				}
				go.countDown();
				for (Future<Object> f : futures) {
					try {
						fillFailures += failedOf(f.get(60, TimeUnit.SECONDS));
					} catch (java.util.concurrent.ExecutionException e) {
						tickExceptions++;
					}
				}
				if (Math.max(spans[0][0], spans[1][0]) < Math.min(spans[0][1], spans[1][1])) {
					overlappedRounds++;
				}
			}
		} finally {
			pool.shutdownNow();
		}
		Thread.sleep(1500);   // 각 백엔드가 쌓아 둔 통계가 공유 메모리로 반영될 시간
		long deadlockCount = deadlocks() - deadlocksBefore;
		report.add("- 두 종목 틱 동시 처리, 계좌 잠금 순서가 엇갈리게 (" + rounds + "회 중 실제로 겹친 회차 " + overlappedRounds
			+ "): PostgreSQL 데드락 " + deadlockCount + "건, 예외로 끝난 틱 " + tickExceptions + "개, 틱 안에서 실패한 체결 "
			+ fillFailures + "건, 마지막 회차까지 체결 " + filledCount() + "/" + expected + "\n");
	}

	/** 두 버전 모두에서 컴파일되도록 반사로 부른다. 변경 전은 void, 변경 후는 MatchResult 를 돌려준다 */
	private Object match(String code) throws Exception {
		Method m = LimitOrderMatchingService.class.getMethod("matchLimitOrders", String.class, BigDecimal.class);
		try {
			return m.invoke(matchingService, code, TICK_PRICE);
		} catch (InvocationTargetException e) {
			throw e.getCause() instanceof Exception ex ? ex : e;
		}
	}

	private static int failedOf(Object result) throws Exception {
		if (result == null) {
			return 0;
		}
		return (int) result.getClass().getMethod("failed").invoke(result);
	}

	private long deadlocks() {
		jdbcTemplate.execute("SELECT pg_stat_clear_snapshot()");
		Long n = jdbcTemplate.queryForObject(
			"SELECT deadlocks FROM pg_stat_database WHERE datname = current_database()", Long.class);
		return n == null ? 0 : n;
	}

	/** 매칭 쪽 커넥션이 orders 에 행 잠금(RowShareLock)을 쥔 것을 확인한다. 틱이 먼저 끝나면 false */
	private boolean waitUntilMatchingHoldsOrderLock(Future<?> tick) throws InterruptedException {
		long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
		while (System.nanoTime() < deadline && !tick.isDone()) {
			Long held = jdbcTemplate.queryForObject("SELECT count(*) FROM pg_locks l JOIN pg_class c ON l.relation = c.oid "
				+ "WHERE c.relname = 'orders' AND l.mode = 'RowShareLock' AND l.granted AND l.pid <> pg_backend_pid()", Long.class);
			if (held != null && held > 0) {
				return true;
			}
			Thread.sleep(1);
		}
		return false;
	}

	private long filledCount() {
		Long n = jdbcTemplate.queryForObject("SELECT count(*) FROM orders WHERE status = 'FILLED'", Long.class);
		return n == null ? 0 : n;
	}

	private static long median(List<Long> values) {
		List<Long> sorted = new ArrayList<>(values);
		Collections.sort(sorted);
		return sorted.get(sorted.size() / 2);
	}

	private Long createAccount() {
		UUID userId = UUID.randomUUID();
		jdbcTemplate.update("INSERT INTO users (user_id, email, nickname, password, created_at, updated_at) "
			+ "VALUES (?, ?, ?, 'password', NOW(), NOW())", userId, "match-" + userId + "@test.com",
			"match-" + userId.toString().substring(0, 8));
		return accountService.createAccount(userId).getVirtualAccountId();
	}
}

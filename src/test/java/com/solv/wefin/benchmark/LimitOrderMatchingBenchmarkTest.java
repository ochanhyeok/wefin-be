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
	 * 취소가 틱이 끝날 때까지 기다리는지 본다. 5번 반복한다.
	 */
	@Test
	void 틱_처리_중_무관한_주문_취소() throws Exception {
		int matchable = 300;
		List<Long> tickMs = new ArrayList<>();
		List<Long> cancelMs = new ArrayList<>();
		ExecutorService pool = Executors.newSingleThreadExecutor();
		try {
			for (int round = 0; round < 5; round++) {
				for (int i = 0; i < matchable; i++) {
					limitOrderService.buyLimit(createAccount(), stockId, 1, TICK_PRICE);
				}
				Long other = createAccount();
				UUID far = limitOrderService.buyLimit(other, stockId, 1, new BigDecimal("50000")).order().getOrderNo();

				long tickStart = System.nanoTime();
				Future<?> tick = pool.submit(() -> matchingService.matchLimitOrders(STOCK_CODE, TICK_PRICE));
				Thread.sleep(50);   // 틱이 시작돼 주문을 잡은 뒤
				long cancelStart = System.nanoTime();
				orderService.cancelOrder(other, far);
				cancelMs.add(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - cancelStart));
				tick.get(60, TimeUnit.SECONDS);
				tickMs.add(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - tickStart));
				if (filledCount() != matchable) {
					throw new IllegalStateException("체결 수 불일치: " + filledCount());
				}
				cleanUp();
			}
		} finally {
			pool.shutdownNow();
		}
		report.add("- 체결 가능 " + matchable + "건 틱 처리 중 무관한 주문 취소 (5회): 취소 소요 중앙값 " + median(cancelMs)
			+ "ms / 최대 " + Collections.max(cancelMs) + "ms, 틱 처리 중앙값 " + median(tickMs) + "ms "
			+ "(초당 약 " + (matchable * 1000L / Math.max(1, median(tickMs))) + "건)\n");
	}

	/**
	 * 수신과 처리를 나눠 종목별 워커가 동시에 돈다고 가정한다. 계좌 10개가 두 종목에 지정가 매수를 걸어 두는데,
	 * 종목 A 는 계좌 1→10, 종목 B 는 10→1 순서로 주문이 쌓여 있다. 두 종목 틱을 동시에 처리하고 20번 반복한다.
	 */
	@Test
	void 두_종목_틱_동시_처리() throws Exception {
		String otherCode = jdbcTemplate.queryForObject(
			"SELECT stock_code FROM stock WHERE stock_code <> ? ORDER BY stock_id LIMIT 1", String.class, STOCK_CODE);
		Long otherStockId = jdbcTemplate.queryForObject("SELECT stock_id FROM stock WHERE stock_code = ?", Long.class, otherCode);
		int rounds = 20;
		int accounts = 10;
		int tickErrors = 0;
		java.util.Map<String, Integer> causes = new java.util.TreeMap<>();
		long expected = 0;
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
				Future<?> a = pool.submit(() -> matchingService.matchLimitOrders(STOCK_CODE, TICK_PRICE));
				Future<?> b = pool.submit(() -> matchingService.matchLimitOrders(otherCode, TICK_PRICE));
				for (Future<?> f : List.of(a, b)) {
					try {
						f.get(60, TimeUnit.SECONDS);
					} catch (java.util.concurrent.ExecutionException e) {
						tickErrors++;
						Throwable root = e;
						while (root.getCause() != null) {
							root = root.getCause();
						}
						String msg = String.valueOf(root.getMessage());
						String key = msg.contains("deadlock detected") ? "deadlock detected" : root.getClass().getSimpleName();
						causes.merge(key, 1, Integer::sum);
					}
				}
			}
		} finally {
			pool.shutdownNow();
		}
		report.add("- 두 종목 틱 동시 처리, 계좌 잠금 순서가 엇갈리게 (" + rounds + "회, 틱 " + rounds * 2 + "개): 예외로 끝난 틱 "
			+ tickErrors + "개 " + causes + ", 마지막 회차까지 체결 " + filledCount() + "/" + expected
			+ " (실패한 틱의 주문은 다음 회차 틱에서 체결됨)\n");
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

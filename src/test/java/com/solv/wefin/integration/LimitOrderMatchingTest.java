package com.solv.wefin.integration;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.BDDMockito.*;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import com.solv.wefin.common.IntegrationTestBase;
import com.solv.wefin.domain.quest.service.QuestProgressService;
import com.solv.wefin.domain.trading.account.service.VirtualAccountService;
import com.solv.wefin.domain.trading.common.TradingConstants;
import com.solv.wefin.domain.trading.market.service.MarketService;
import com.solv.wefin.domain.trading.matching.service.LimitOrderMatchingService;
import com.solv.wefin.domain.trading.matching.service.LimitOrderMatchingService.MatchResult;
import com.solv.wefin.domain.trading.order.service.LimitOrderService;
import com.solv.wefin.domain.trading.order.service.OrderService;

/**
 * 지정가 매칭을 주문 단위 트랜잭션으로 나눈 뒤의 동작. 변경 전후 수치는 LimitOrderMatchingBenchmarkTest.
 */
@SpringBootTest
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class LimitOrderMatchingTest extends IntegrationTestBase {

	private static final String STOCK_CODE = "005930";
	private static final BigDecimal PRICE = new BigDecimal("100000");
	private static final BigDecimal RESERVE_PRICE = new BigDecimal("110000");

	@Autowired
	private LimitOrderMatchingService matchingService;
	@Autowired
	private LimitOrderService limitOrderService;
	@Autowired
	private OrderService orderService;
	@Autowired
	private VirtualAccountService accountService;
	@Autowired
	private TransactionTemplate transactionTemplate;
	@Autowired
	private JdbcTemplate jdbcTemplate;

	@MockitoBean
	private MarketService marketPriceProvider;
	@MockitoBean
	private QuestProgressService questProgressService;

	private Long stockId;

	@BeforeEach
	void setUp() {
		given(marketPriceProvider.getCurrentPrice(anyString())).willReturn(PRICE);
		stockId = jdbcTemplate.queryForObject("SELECT stock_id FROM stock WHERE stock_code = ?", Long.class, STOCK_CODE);
	}

	@AfterEach
	void cleanUp() {
		jdbcTemplate.execute("DROP TRIGGER IF EXISTS test_poison ON trade");
		jdbcTemplate.execute("DROP FUNCTION IF EXISTS test_poison_fn()");
		jdbcTemplate.execute("DELETE FROM order_matched_outbox");
		jdbcTemplate.execute("DELETE FROM cash_ledger");
		jdbcTemplate.execute("DELETE FROM trade");
		jdbcTemplate.execute("DELETE FROM orders");
		jdbcTemplate.execute("DELETE FROM portfolio");
		jdbcTemplate.execute("DELETE FROM virtual_account");
		jdbcTemplate.execute("DELETE FROM users WHERE email LIKE 'lom-%'");
	}

	@Test
	void 한_주문이_실패해도_나머지는_체결되고_실패한_주문은_다음_틱에_체결된다() {
		List<Long> orderIds = new ArrayList<>();
		for (int i = 0; i < 5; i++) {   // 주문가가 틱보다 높아 체결 시 차액 환불이 원장에 남는다
			orderIds.add(limitOrderService.buyLimit(createAccount(), stockId, 1, new BigDecimal("110000")).order().getOrderId());
		}
		Long poison = orderIds.get(2);
		jdbcTemplate.execute("CREATE FUNCTION test_poison_fn() RETURNS trigger AS $$ BEGIN "
			+ "IF NEW.order_id = " + poison + " THEN RAISE EXCEPTION 'poison'; END IF; RETURN NEW; END $$ LANGUAGE plpgsql");
		jdbcTemplate.execute("CREATE TRIGGER test_poison BEFORE INSERT ON trade FOR EACH ROW EXECUTE FUNCTION test_poison_fn()");

		MatchResult first = matchingService.matchLimitOrders(STOCK_CODE, PRICE);

		assertThat(first).isEqualTo(new MatchResult(4, 0, 1));
		assertThat(status(poison)).isEqualTo("PENDING");
		// 실패한 주문은 잔고·원장·체결 내역 모두 롤백돼 흔적이 없다
		assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM trade WHERE order_id = ?", Long.class, poison)).isZero();
		assertThat(jdbcTemplate.queryForObject(
			"SELECT count(*) FROM cash_ledger WHERE order_id = ? AND entry_type <> 'LIMIT_BUY_RESERVE'", Long.class, poison)).isZero();

		jdbcTemplate.execute("DROP TRIGGER test_poison ON trade");
		assertThat(matchingService.matchLimitOrders(STOCK_CODE, PRICE)).isEqualTo(new MatchResult(1, 0, 0));
		assertThat(status(poison)).isEqualTo("FILLED");
	}

	@Test
	void 가격_조건이_맞지_않는_주문은_고르지도_잠그지도_않는다() throws Exception {
		Long buyer = createAccount();
		UUID far = limitOrderService.buyLimit(buyer, stockId, 1, new BigDecimal("50000")).order().getOrderNo();
		limitOrderService.buyLimit(createAccount(), stockId, 1, PRICE);

		// 무관한 주문을 다른 트랜잭션이 잡고 있어도 틱은 기다리지 않는다
		CountDownLatch locked = new CountDownLatch(1);
		CountDownLatch release = new CountDownLatch(1);
		ExecutorService pool = Executors.newSingleThreadExecutor();
		try {
			Future<?> holder = pool.submit(() -> transactionTemplate.executeWithoutResult(s -> {
				jdbcTemplate.queryForList("SELECT 1 FROM orders WHERE order_no = ? FOR UPDATE", far);
				locked.countDown();
				await(release);
			}));
			assertThat(locked.await(5, TimeUnit.SECONDS)).isTrue();

			MatchResult result = matchingService.matchLimitOrders(STOCK_CODE, PRICE);

			assertThat(result).isEqualTo(new MatchResult(1, 0, 0));
			release.countDown();
			holder.get(5, TimeUnit.SECONDS);
		} finally {
			release.countDown();
			pool.shutdownNow();
		}
		assertThat(jdbcTemplate.queryForObject("SELECT status FROM orders WHERE order_no = ?", String.class, far))
			.isEqualTo("PENDING");
	}

	@Test
	void 다른_트랜잭션이_잡고_있는_주문은_건너뛰고_다음_틱에_체결한다() throws Exception {
		Long busyOrder = limitOrderService.buyLimit(createAccount(), stockId, 1, PRICE).order().getOrderId();
		limitOrderService.buyLimit(createAccount(), stockId, 1, PRICE);

		CountDownLatch locked = new CountDownLatch(1);
		CountDownLatch release = new CountDownLatch(1);
		ExecutorService pool = Executors.newSingleThreadExecutor();
		try {
			Future<?> holder = pool.submit(() -> transactionTemplate.executeWithoutResult(s -> {
				jdbcTemplate.queryForList("SELECT 1 FROM orders WHERE order_id = ? FOR UPDATE", busyOrder);
				locked.countDown();
				await(release);
			}));
			assertThat(locked.await(5, TimeUnit.SECONDS)).isTrue();

			assertThat(matchingService.matchLimitOrders(STOCK_CODE, PRICE)).isEqualTo(new MatchResult(1, 1, 0));
			release.countDown();
			holder.get(5, TimeUnit.SECONDS);
		} finally {
			release.countDown();
			pool.shutdownNow();
		}
		assertThat(status(busyOrder)).isEqualTo("PENDING");

		assertThat(matchingService.matchLimitOrders(STOCK_CODE, PRICE)).isEqualTo(new MatchResult(1, 0, 0));
		assertThat(status(busyOrder)).isEqualTo("FILLED");
	}

	@Test
	void 틱을_받은_뒤에_낸_주문은_그_틱의_가격으로_체결하지_않는다() {
		OffsetDateTime tickReceivedAt = OffsetDateTime.now();   // 큐에서 기다리는 사이에
		Long orderId = limitOrderService.buyLimit(createAccount(), stockId, 1, PRICE).order().getOrderId();   // 주문이 들어옴

		assertThat(matchingService.matchLimitOrders(STOCK_CODE, PRICE, tickReceivedAt)).isEqualTo(new MatchResult(0, 0, 0));
		assertThat(status(orderId)).isEqualTo("PENDING");

		assertThat(matchingService.matchLimitOrders(STOCK_CODE, PRICE)).isEqualTo(new MatchResult(1, 0, 0));
	}

	@Test
	void 틱을_받은_뒤에_정정한_주문은_그_틱의_가격으로_체결하지_않는다() throws Exception {
		Long account = createAccount();
		var order = limitOrderService.buyLimit(account, stockId, 1, new BigDecimal("90000")).order();
		Thread.sleep(5);
		OffsetDateTime tickReceivedAt = OffsetDateTime.now();
		Thread.sleep(5);
		orderService.modifyOrder(account, order.getOrderNo(), PRICE, 1);   // 틱 뒤에 체결 가능한 가격으로 정정

		assertThat(matchingService.matchLimitOrders(STOCK_CODE, PRICE, tickReceivedAt)).isEqualTo(new MatchResult(0, 0, 0));
		assertThat(matchingService.matchLimitOrders(STOCK_CODE, PRICE)).isEqualTo(new MatchResult(1, 0, 0));
	}

	@Test
	void 취소된_주문은_체결하지_않는다() {
		Long account = createAccount();
		UUID orderNo = limitOrderService.buyLimit(account, stockId, 1, PRICE).order().getOrderNo();
		orderService.cancelOrder(account, orderNo);

		assertThat(matchingService.matchLimitOrders(STOCK_CODE, PRICE)).isEqualTo(new MatchResult(0, 0, 0));
	}

	@Test
	void 두_종목_틱을_동시에_처리해도_계좌_잠금_순서가_엇갈려_데드락이_나지_않는다() throws Exception {
		String otherCode = jdbcTemplate.queryForObject(
			"SELECT stock_code FROM stock WHERE stock_code <> ? ORDER BY stock_id LIMIT 1", String.class, STOCK_CODE);
		Long otherStockId = jdbcTemplate.queryForObject("SELECT stock_id FROM stock WHERE stock_code = ?", Long.class, otherCode);
		int accounts = 10;
		ExecutorService pool = Executors.newFixedThreadPool(2);
		try {
			for (int round = 0; round < 10; round++) {
				List<Long> ids = new ArrayList<>();
				for (int i = 0; i < accounts; i++) {
					ids.add(createAccount());
				}
				// 주문가 110,000 > 체결가 100,000 이라 체결마다 같은 계좌에 차액 환불이 일어난다
				ids.forEach(id -> limitOrderService.buyLimit(id, stockId, 1, RESERVE_PRICE));
				for (int i = accounts - 1; i >= 0; i--) {
					limitOrderService.buyLimit(ids.get(i), otherStockId, 1, RESERVE_PRICE);
				}
				Map<Long, BigDecimal> before = new HashMap<>();
				ids.forEach(id -> before.put(id, balance(id)));
				CountDownLatch start = new CountDownLatch(1);
				Future<MatchResult> a = pool.submit(() -> {
					start.await();
					return matchingService.matchLimitOrders(STOCK_CODE, PRICE);
				});
				Future<MatchResult> b = pool.submit(() -> {
					start.await();
					return matchingService.matchLimitOrders(otherCode, PRICE);
				});
				start.countDown();

				assertThat(a.get(30, TimeUnit.SECONDS)).isEqualTo(new MatchResult(accounts, 0, 0));
				assertThat(b.get(30, TimeUnit.SECONDS)).isEqualTo(new MatchResult(accounts, 0, 0));

				// 계좌마다 두 체결의 환불이 모두 반영되고, 종목마다 보유 1주, 체결 내역 1건씩
				BigDecimal refundPerFill = refund(RESERVE_PRICE, PRICE);
				for (Long id : ids) {
					assertThat(balance(id)).isEqualByComparingTo(before.get(id).add(refundPerFill.multiply(BigDecimal.valueOf(2))));
					assertThat(holding(id, stockId)).isEqualTo(1);
					assertThat(holding(id, otherStockId)).isEqualTo(1);
					assertThat(jdbcTemplate.queryForObject(
						"SELECT count(*) FROM trade WHERE virtual_account_id = ?", Long.class, id)).isEqualTo(2);
				}
			}
		} finally {
			pool.shutdownNow();
		}
	}

	private BigDecimal balance(Long accountId) {
		return jdbcTemplate.queryForObject("SELECT balance FROM virtual_account WHERE virtual_account_id = ?",
			BigDecimal.class, accountId);
	}

	private int holding(Long accountId, Long stock) {
		Integer q = jdbcTemplate.queryForObject("SELECT COALESCE(SUM(quantity), 0) FROM portfolio "
			+ "WHERE virtual_account_id = ? AND stock_id = ?", Integer.class, accountId, stock);
		return q == null ? 0 : q;
	}

	/** 예약금(주문가 + 수수료) - 실제 비용(체결가 + 수수료). 수수료는 원 단위 절사 */
	private static BigDecimal refund(BigDecimal reservePrice, BigDecimal fillPrice) {
		BigDecimal reserveFee = reservePrice.multiply(TradingConstants.FEE_RATE).setScale(0, RoundingMode.DOWN);
		BigDecimal fillFee = fillPrice.multiply(TradingConstants.FEE_RATE).setScale(0, RoundingMode.DOWN);
		return reservePrice.add(reserveFee).subtract(fillPrice).subtract(fillFee);
	}

	private String status(Long orderId) {
		return jdbcTemplate.queryForObject("SELECT status FROM orders WHERE order_id = ?", String.class, orderId);
	}

	private static void await(CountDownLatch latch) {
		try {
			latch.await(10, TimeUnit.SECONDS);
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
		}
	}

	private Long createAccount() {
		UUID userId = UUID.randomUUID();
		jdbcTemplate.update("INSERT INTO users (user_id, email, nickname, password, created_at, updated_at) "
			+ "VALUES (?, ?, ?, 'password', NOW(), NOW())", userId, "lom-" + userId + "@test.com",
			"lom-" + userId.toString().substring(0, 8));
		return accountService.createAccount(userId).getVirtualAccountId();
	}
}

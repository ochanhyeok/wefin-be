package com.solv.wefin.integration;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.BDDMockito.*;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.messaging.MessagingException;
import org.springframework.messaging.simp.SimpMessagingTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import com.fasterxml.jackson.databind.JsonNode;
import com.solv.wefin.common.IntegrationTestBase;
import com.solv.wefin.domain.quest.service.QuestProgressService;
import com.solv.wefin.domain.trading.account.service.VirtualAccountService;
import com.solv.wefin.domain.trading.market.service.MarketService;
import com.solv.wefin.domain.trading.matching.event.OrderMatchedEvent;
import com.solv.wefin.domain.trading.matching.outbox.OrderMatchedOutboxRelay;
import com.solv.wefin.domain.trading.matching.outbox.OrderMatchedOutboxRepository;
import com.solv.wefin.domain.trading.order.dto.OrderResult;
import com.solv.wefin.domain.trading.order.entity.OrderType;
import com.solv.wefin.domain.trading.order.service.MarketOrderFacade;

/**
 * 체결 알림 outbox. "체결이 커밋됐으면 알림은 언젠가 반드시 브로커로 나간다"와
 * "두 번 나가더라도 같은 eventId 라 받는 쪽이 거를 수 있다"를 검증한다.
 *
 * <p>서버가 죽는 상황은 트랜잭션이 커밋되지 않고 끝나는 것으로 재현한다. DB 입장에서 프로세스 종료와 같다.
 * 폴링 스케줄러는 test 프로필에서 꺼 두고 {@link OrderMatchedOutboxRelay#relayOnce()} 를 직접 부른다.</p>
 */
@SpringBootTest
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class OrderMatchedOutboxTest extends IntegrationTestBase {

	private static final BigDecimal PRICE = new BigDecimal("100000");

	@Autowired
	private MarketOrderFacade facade;
	@Autowired
	private VirtualAccountService accountService;
	@Autowired
	private OrderMatchedOutboxRelay relay;
	@Autowired
	private ApplicationEventPublisher eventPublisher;
	@Autowired
	private TransactionTemplate transactionTemplate;
	@Autowired
	private JdbcTemplate jdbcTemplate;

	@MockitoSpyBean
	private OrderMatchedOutboxRepository outboxRepository;
	@MockitoBean
	private SimpMessagingTemplate messagingTemplate;
	@MockitoBean
	private MarketService marketPriceProvider;
	@MockitoBean
	private QuestProgressService questProgressService;

	/** 사용자 큐로 나간 알림 본문. 두 스레드가 동시에 보내는 테스트가 있어 스레드 안전한 리스트에 쌓는다 */
	private final List<JsonNode> delivered = new CopyOnWriteArrayList<>();

	private Long stockId;
	private Long accountId;
	private UUID userId;

	@BeforeEach
	void setUp() {
		jdbcTemplate.execute("DELETE FROM order_matched_outbox");   // 다른 통합 테스트의 체결이 남긴 행
		given(marketPriceProvider.getCurrentPrice(anyString())).willReturn(PRICE);
		willAnswer(inv -> {
			delivered.add(inv.getArgument(2));
			return null;
		}).given(messagingTemplate).convertAndSendToUser(anyString(), anyString(), any(Object.class));
		stockId = jdbcTemplate.queryForObject("SELECT stock_id FROM stock WHERE stock_code = '005930'", Long.class);
		userId = UUID.randomUUID();
		jdbcTemplate.update("INSERT INTO users (user_id, email, nickname, password, created_at, updated_at) "
			+ "VALUES (?, ?, ?, 'password', NOW(), NOW())", userId, "outbox-" + userId + "@test.com",
			"outbox-" + userId.toString().substring(0, 8));
		accountId = accountService.createAccount(userId).getVirtualAccountId();
	}

	@AfterEach
	void cleanUp() {
		jdbcTemplate.execute("DELETE FROM order_matched_outbox");
		jdbcTemplate.execute("DELETE FROM cash_ledger");
		jdbcTemplate.execute("DELETE FROM trade");
		jdbcTemplate.execute("DELETE FROM orders");
		jdbcTemplate.execute("DELETE FROM order_idempotency");
		jdbcTemplate.execute("DELETE FROM portfolio");
		jdbcTemplate.execute("DELETE FROM virtual_account");
		jdbcTemplate.execute("DELETE FROM users WHERE email LIKE 'outbox-%'");
	}

	@Test
	void 체결이_커밋되면_outbox에_남고_릴레이가_사용자_큐로_보낸다() {
		OrderResult result = facade.buyMarket(accountId, stockId, 2, UUID.randomUUID().toString());

		// 커밋 직후, 릴레이가 돌기 전에 서버가 죽어도 이 행은 남아 있다
		assertThat(delivered).isEmpty();
		assertThat(statuses()).containsExactly("PENDING");

		assertThat(relay.relayOnce()).isEqualTo(1);

		assertThat(statuses()).containsExactly("SENT");
		then(messagingTemplate).should().convertAndSendToUser(eq(userId.toString()), eq("/queue/orders"), any(Object.class));
		JsonNode body = delivered.get(0);
		assertThat(body.get("orderNo").asText()).isEqualTo(result.info().order().getOrderNo().toString());
		assertThat(body.get("quantity").asInt()).isEqualTo(2);
		assertThat(body.get("eventId").asText()).isEqualTo(eventIds().get(0).toString());
	}

	@Test
	void 금액은_double을_거치지_않고_기록한_소수_그대로_나간다() {
		BigDecimal balance = new BigDecimal("10000000.01");
		transactionTemplate.executeWithoutResult(status -> eventPublisher.publishEvent(OrderMatchedEvent.ofBuy(
			userId, OrderType.LIMIT, UUID.randomUUID(), "005930", "삼성전자", 1, PRICE, new BigDecimal("15.5"),
			balance, OffsetDateTime.now())));

		relay.relayOnce();

		JsonNode body = delivered.get(0);
		assertThat(body.get("balance").isBigDecimal()).isTrue();
		assertThat(body.get("balance").decimalValue()).isEqualByComparingTo(balance);
		assertThat(body.get("balance").toString()).isEqualTo("10000000.01");
		assertThat(body.get("fee").decimalValue()).isEqualByComparingTo("15.5");
	}

	@Test
	void 체결_트랜잭션이_롤백되면_outbox_행도_남지_않는다() {
		UUID orderNo = facade.buyMarket(accountId, stockId, 1, UUID.randomUUID().toString()).info().order().getOrderNo();
		jdbcTemplate.execute("DELETE FROM order_matched_outbox");

		transactionTemplate.executeWithoutResult(status -> {
			eventPublisher.publishEvent(sampleEvent(orderNo));
			status.setRollbackOnly();
		});

		assertThat(statuses()).isEmpty();
	}

	@Test
	void 트랜잭션_밖에서_체결_이벤트를_발행하면_조용히_넘어가지_않고_예외() {
		UUID orderNo = facade.buyMarket(accountId, stockId, 1, UUID.randomUUID().toString()).info().order().getOrderNo();

		assertThatThrownBy(() -> eventPublisher.publishEvent(sampleEvent(orderNo)))
			.isInstanceOf(IllegalTransactionStateException.class);
	}

	@Test
	void 보낸_뒤_SENT로_바꾸기_전에_죽으면_다시_보내고_두_번_모두_같은_eventId() {
		facade.buyMarket(accountId, stockId, 1, UUID.randomUUID().toString());
		willThrow(new RuntimeException("SENT 기록 직전 서버 종료")).given(outboxRepository).markSent(anyList());

		assertThatThrownBy(() -> relay.relayOnce()).hasMessageContaining("서버 종료");
		reset(outboxRepository);   // 재시작: 이후로는 실제 쿼리
		assertThat(statuses()).containsExactly("PENDING");   // 커밋되지 않아 잠금도 풀리고 상태도 그대로

		assertThat(relay.relayOnce()).isEqualTo(1);

		assertThat(statuses()).containsExactly("SENT");
		assertThat(delivered).hasSize(2);
		assertThat(delivered).extracting(n -> n.get("eventId").asText()).containsOnly(eventIds().get(0).toString());
	}

	@Test
	void 브로커_전송이_실패하면_뒤로_미뤄_재시도하고_상한을_넘기면_FAILED() {
		facade.buyMarket(accountId, stockId, 1, UUID.randomUUID().toString());
		willThrow(new MessagingException("broker down"))
			.given(messagingTemplate).convertAndSendToUser(anyString(), anyString(), any(Object.class));

		assertThat(relay.relayOnce()).isZero();

		Map<String, Object> row = jdbcTemplate.queryForMap(
			"SELECT status, attempt_count, next_attempt_at > now() AS deferred FROM order_matched_outbox");
		assertThat(row.get("status")).isEqualTo("PENDING");
		assertThat(row.get("attempt_count")).isEqualTo(1);
		assertThat(row.get("deferred")).isEqualTo(true);
		assertThat(relay.relayOnce()).as("미뤄진 동안에는 다시 잡지 않는다").isZero();
		then(messagingTemplate).should(times(1)).convertAndSendToUser(anyString(), anyString(), any(Object.class));

		// 상한 직전까지 실패했다고 두고, 보낼 때가 됐다고 당긴다
		jdbcTemplate.update("UPDATE order_matched_outbox SET attempt_count = ?, next_attempt_at = now()",
			OrderMatchedOutboxRelay.MAX_ATTEMPTS - 1);
		relay.relayOnce();

		assertThat(statuses()).containsExactly("FAILED");
	}

	@Test
	void 릴레이_두_개가_동시에_돌아도_각_알림은_한_번씩만_나간다() throws Exception {
		int rows = OrderMatchedOutboxRelay.BATCH_SIZE + 50;   // 한 배치에 다 담기지 않아 두 릴레이가 나눠 가진다
		for (int i = 0; i < rows; i++) {
			appendRaw();
		}
		// 보내는 데 시간이 걸리게 해 두 릴레이가 확실히 겹치게 한다
		willAnswer(inv -> {
			delivered.add(inv.getArgument(2));
			Thread.sleep(5);
			return null;
		}).given(messagingTemplate).convertAndSendToUser(anyString(), anyString(), any(Object.class));

		ExecutorService pool = Executors.newFixedThreadPool(2);
		CountDownLatch start = new CountDownLatch(1);
		try {
			Future<Integer> a = pool.submit(() -> {
				start.await();
				return relay.relayOnce();
			});
			Future<Integer> b = pool.submit(() -> {
				start.await();
				return relay.relayOnce();
			});
			start.countDown();
			int sentA = a.get(30, TimeUnit.SECONDS);
			int sentB = b.get(30, TimeUnit.SECONDS);

			assertThat(sentA + sentB).isEqualTo(rows);
			assertThat(sentA).isPositive();
			assertThat(sentB).isPositive();
		} finally {
			pool.shutdownNow();
		}

		Map<String, Long> perEvent = delivered.stream()
			.collect(Collectors.groupingBy(n -> n.get("eventId").asText(), Collectors.counting()));
		assertThat(perEvent).hasSize(rows);
		assertThat(perEvent.values()).containsOnly(1L);
		assertThat(statuses()).containsOnly("SENT");
	}

	@Test
	void 정리는_7일_지난_SENT만_지우고_PENDING과_FAILED는_남긴다() {
		UUID oldSent = appendRaw();
		UUID recentSent = appendRaw();
		UUID oldPending = appendRaw();
		UUID oldFailed = appendRaw();
		jdbcTemplate.update("UPDATE order_matched_outbox SET status = 'SENT', sent_at = now() - interval '8 days' WHERE event_id = ?", oldSent);
		jdbcTemplate.update("UPDATE order_matched_outbox SET status = 'SENT', sent_at = now() - interval '6 days' WHERE event_id = ?", recentSent);
		jdbcTemplate.update("UPDATE order_matched_outbox SET created_at = now() - interval '30 days' WHERE event_id IN (?, ?)", oldPending, oldFailed);
		jdbcTemplate.update("UPDATE order_matched_outbox SET status = 'FAILED' WHERE event_id = ?", oldFailed);

		Integer deleted = transactionTemplate.execute(status -> outboxRepository.deleteSentBefore(7, 1000));

		assertThat(deleted).isEqualTo(1);
		assertThat(eventIds()).containsExactlyInAnyOrder(recentSent, oldPending, oldFailed);
	}

	private UUID appendRaw() {
		UUID eventId = UUID.randomUUID();
		transactionTemplate.executeWithoutResult(status -> outboxRepository.append(eventId, userId, UUID.randomUUID(),
			"{\"eventId\":\"" + eventId + "\"}"));
		return eventId;
	}

	private OrderMatchedEvent sampleEvent(UUID orderNo) {
		return OrderMatchedEvent.ofBuy(userId, OrderType.MARKET, orderNo, "005930", "삼성전자", 1, PRICE,
			BigDecimal.ZERO, BigDecimal.ZERO, OffsetDateTime.now());
	}

	private List<String> statuses() {
		return jdbcTemplate.queryForList("SELECT status FROM order_matched_outbox ORDER BY outbox_id", String.class);
	}

	private List<UUID> eventIds() {
		return jdbcTemplate.queryForList("SELECT event_id FROM order_matched_outbox ORDER BY outbox_id", UUID.class);
	}
}

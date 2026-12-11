package com.solv.wefin.domain.trading.matching.service;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.List;

import org.springframework.stereotype.Service;

import com.solv.wefin.domain.trading.common.StockInfoProvider;
import com.solv.wefin.domain.trading.order.repository.OrderRepository;
import com.solv.wefin.domain.trading.stock.entity.Stock;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * 시세 틱 하나에 대해 체결 가능한 지정가 주문을 찾아 한 건씩 체결한다.
 *
 * <p>틱 전체를 트랜잭션 하나로 묶지 않는다. 예전에는 한 종목의 대기 주문을 모두 잠그고 한 트랜잭션에서 처리해서,
 * 한 건이 실패하면 그 틱의 체결이 모두 롤백됐고 같은 주문이 매 틱 같은 자리에서 실패하면 그 종목 체결이 계속 막혔다.
 * 지금은 실패한 주문만 롤백되고 로그를 남긴 뒤 다음 주문으로 넘어간다.</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class LimitOrderMatchingService {

    private final StockInfoProvider stockInfoProvider;
    private final OrderRepository orderRepository;
    private final LimitOrderFillService fillService;

    /** 지금 받은 틱으로 매칭한다. */
    public MatchResult matchLimitOrders(String stockCode, BigDecimal currentPrice) {
        return matchLimitOrders(stockCode, currentPrice, OffsetDateTime.now());
    }

    /**
     * @param tickReceivedAt 틱을 받은 시각. 이 시각 뒤에 생성·정정된 주문은 이 틱으로 체결하지 않는다.
     *                       큐에서 기다린 틱이 그 사이 들어온 주문을 지난 가격으로 체결하지 않게 하려는 것이다.
     */
    public MatchResult matchLimitOrders(String stockCode, BigDecimal currentPrice, OffsetDateTime tickReceivedAt) {
        Stock stock = stockInfoProvider.getStockByCode(stockCode);
        List<Long> orderIds = orderRepository.findMatchableLimitOrderIds(stock.getId(), currentPrice, tickReceivedAt);

        int filled = 0;
        int skipped = 0;
        int failed = 0;
        for (Long orderId : orderIds) {
            try {
                if (fillService.fill(orderId, stock, currentPrice, tickReceivedAt)) {
                    filled++;
                } else {
                    skipped++;
                }
            } catch (Exception e) {
                failed++;
                log.error("지정가 체결 실패, 다음 주문으로 진행: orderId={}, stockCode={}, price={}",
                        orderId, stockCode, currentPrice, e);
            }
        }
        return new MatchResult(filled, skipped, failed);
    }

    /**
     * @param skipped 다른 트랜잭션이 잡고 있었거나 그 사이 상태·가격이 바뀌어 이번 틱에 건너뛴 수
     * @param failed  예외로 롤백된 수. 다음 틱에 다시 시도된다
     */
    public record MatchResult(int filled, int skipped, int failed) {
    }
}

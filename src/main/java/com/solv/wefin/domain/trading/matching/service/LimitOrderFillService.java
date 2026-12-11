package com.solv.wefin.domain.trading.matching.service;

import com.solv.wefin.domain.trading.ledger.service.CashLedgerService;
import com.solv.wefin.domain.trading.ledger.entity.CashLedgerType;
import com.solv.wefin.domain.trading.account.entity.VirtualAccount;
import com.solv.wefin.domain.trading.account.service.VirtualAccountService;
import com.solv.wefin.domain.trading.common.TradingConstants;
import com.solv.wefin.domain.trading.matching.event.OrderMatchedEvent;
import com.solv.wefin.domain.trading.order.entity.Order;
import com.solv.wefin.domain.trading.order.entity.OrderSide;
import com.solv.wefin.domain.trading.order.entity.OrderType;
import com.solv.wefin.domain.trading.order.repository.OrderRepository;
import com.solv.wefin.domain.trading.portfolio.service.PortfolioService;
import com.solv.wefin.domain.trading.stock.entity.Stock;
import com.solv.wefin.domain.trading.trade.service.TradeService;

import lombok.RequiredArgsConstructor;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.OffsetDateTime;

/**
 * 지정가 주문 한 건을 체결한다. 주문 하나가 트랜잭션 하나다.
 *
 * <p>잠금 순서는 주문 → 계좌로, 사용자 취소·정정 경로(OrderService)와 같다.
 * 한 트랜잭션이 계좌 하나만 잠그므로 여러 종목의 틱을 동시에 처리해도 매칭끼리 계좌를 서로 반대 순서로 잡지 않는다.</p>
 */
@Service
@RequiredArgsConstructor
public class LimitOrderFillService {

    private final OrderRepository orderRepository;
    private final TradeService tradeService;
    private final ApplicationEventPublisher eventPublisher;
    private final VirtualAccountService virtualAccountService;
    private final PortfolioService portfolioService;
    private final CashLedgerService cashLedgerService;

    /**
     * @return 체결했으면 true. 다른 트랜잭션이 잡고 있거나(SKIP LOCKED), 그 사이 취소·체결됐거나,
     *         정정으로 가격 조건이 바뀌었으면 false
     */
    @Transactional
    public boolean fill(Long orderId, Stock stock, BigDecimal currentPrice, OffsetDateTime tickReceivedAt) {
        Order order = orderRepository.lockForMatching(orderId).orElse(null);
        if (order == null || !isMatchable(order, currentPrice, tickReceivedAt)) {
            return false;
        }
        if (order.getSide() == OrderSide.BUY) {
            matchBuyOrder(order, stock, currentPrice);
        } else {
            matchSellOrder(order, stock, currentPrice);
        }
        return true;
    }

    /** ID 를 고른 뒤 잠그기 전에 사용자가 가격을 정정했을 수 있어, 잠근 뒤 다시 확인한다 */
    static boolean isMatchable(Order order, BigDecimal currentPrice, OffsetDateTime tickReceivedAt) {
        if (order.getOrderType() != OrderType.LIMIT || order.getRequestPrice() == null) {
            return false;
        }
        if (order.getUpdatedAt() != null && order.getUpdatedAt().isAfter(tickReceivedAt)) {
            return false;   // 틱을 받은 뒤 생성·정정된 주문
        }
        int cmp = currentPrice.compareTo(order.getRequestPrice());
        return order.getSide() == OrderSide.BUY ? cmp <= 0 : cmp >= 0;
    }

    private void matchBuyOrder(Order order, Stock stock, BigDecimal currentPrice) {
        int matchedQuantity = order.getQuantity() - order.getFilledQuantity();

        // 실제 거래 금액/수수료 (체결가 기준)
        BigDecimal actualCost = currentPrice.multiply(BigDecimal.valueOf(matchedQuantity));
        BigDecimal actualFee = actualCost
                .multiply(TradingConstants.FEE_RATE)
                .setScale(0, RoundingMode.DOWN);

        // 묶여있던 해당 몫 (주문가 기준)
        BigDecimal reservedCost = order.getRequestPrice()
                .multiply(BigDecimal.valueOf(matchedQuantity));
        BigDecimal reservedFee = reservedCost
                .multiply(TradingConstants.FEE_RATE)
                .setScale(0, RoundingMode.DOWN);

        // 차액 환급 (requestPrice ≥ currentPrice 이므로 항상 ≥ 0)
        BigDecimal refund = reservedCost.add(reservedFee)
                .subtract(actualCost).subtract(actualFee);

        VirtualAccount account = virtualAccountService.getAccountWithLock(
                order.getVirtualAccountId());
        if (refund.compareTo(BigDecimal.ZERO) > 0) {
            account.deposit(refund);
            cashLedgerService.record(order.getVirtualAccountId(), CashLedgerType.LIMIT_BUY_FILL_REFUND, refund,
                    order.getOrderId());
        }

        // 포트폴리오에 실제 보유 증가 (체결가가 새 매입 단가)
        portfolioService.addHolding(
                order.getVirtualAccountId(), stock.getId(), matchedQuantity,
                currentPrice, order.getCurrency()
        );

        // Trade 생성 (actualFee 사용)
        tradeService.createBuyTrade(
                order.getOrderId(), order.getVirtualAccountId(), stock.getId(),
                matchedQuantity, currentPrice, actualCost, actualFee,
                order.getCurrency(), order.getExchangeRate()
        );

        order.fillPartially(matchedQuantity);
        OffsetDateTime matchedAt = OffsetDateTime.now();

        eventPublisher.publishEvent(OrderMatchedEvent.ofBuy(
                account.getUserId(), OrderType.LIMIT, order.getOrderNo(), stock.getStockCode(), stock.getStockName(),
                matchedQuantity, currentPrice, actualFee, account.getBalance(), matchedAt
        ));
    }

    private void matchSellOrder(Order order, Stock stock, BigDecimal currentPrice) {
        int matchedQuantity = order.getQuantity() - order.getFilledQuantity();

        // 실제 거래 금액/수수료/세금 (체결가 기준)
        BigDecimal actualAmount = currentPrice.multiply(BigDecimal.valueOf(matchedQuantity));
        BigDecimal actualFee = actualAmount
                .multiply(TradingConstants.FEE_RATE)
                .setScale(0, RoundingMode.DOWN);
        BigDecimal actualTax = actualAmount
                .multiply(TradingConstants.TAX_RATE)
                .setScale(0, RoundingMode.DOWN);

        // 실현손익 = (체결가 - 주문 생성 시점의 avgPrice 스냅샷) × 수량
        BigDecimal realizedProfit = currentPrice
                .subtract(order.getReservedAvgPrice())
                .multiply(BigDecimal.valueOf(matchedQuantity));

        // 매도 대금에서 수수료/세금 차감 후 계좌 입금
        BigDecimal netDeposit = actualAmount.subtract(actualFee).subtract(actualTax);

        VirtualAccount account = virtualAccountService.getAccountWithLock(
                order.getVirtualAccountId());
        account.deposit(netDeposit);
        cashLedgerService.record(order.getVirtualAccountId(), CashLedgerType.LIMIT_SELL_FILL, netDeposit,
                order.getOrderId());
        account.addProfit(realizedProfit);

        // 포트폴리오는 건드리지 않음 (생성 시점에 이미 deductQuantity 완료)

        tradeService.createSellTrade(
                order.getOrderId(), order.getVirtualAccountId(), stock.getId(),
                matchedQuantity, currentPrice, actualAmount, actualFee, actualTax,
                realizedProfit, order.getCurrency(), order.getExchangeRate()
        );

        order.fillPartially(matchedQuantity);
        OffsetDateTime matchedAt = OffsetDateTime.now();

        eventPublisher.publishEvent(OrderMatchedEvent.ofSell(
                account.getUserId(), OrderType.LIMIT, order.getOrderNo(), stock.getStockCode(), stock.getStockName(),
                matchedQuantity, currentPrice, actualFee, actualTax,
                realizedProfit, account.getBalance(), matchedAt
        ));
    }
}

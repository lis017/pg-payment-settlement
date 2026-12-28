package com.toss.cashback.domain.settlement.cancellation;

import com.toss.cashback.domain.settlement.entity.SettlementRecord;
import com.toss.cashback.domain.settlement.entity.SettlementStatus;
import com.toss.cashback.domain.settlement.repository.SettlementRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

@Component
@RequiredArgsConstructor
public class SettlementPayoutAmounts {
    private final PartialRefundRepository refunds;
    private final SettlementOffsetRepository offsets;
    private final SettlementRepository settlements;

    /** Called within the transaction holding the current payment and settlement row locks. */
    public long reserve(SettlementRecord settlement) {
        if (settlement.getPayoutAmount() != null) {
            return settlement.getPayoutAmount();
        }
        long beforePayout = refunds.findBySettlementIdAndDeferredFalse(settlement.getId()).stream()
                .mapToLong(PartialRefund::getMerchantAmount).sum();
        long available = settlement.getNetAmount() - beforePayout;

        if (available > 0) {
            for (PartialRefund refund : refunds.findByMerchantIdAndDeferredTrueOrderById(settlement.getMerchantAccountId())) {
                if (refund.getSettlementId() == settlement.getId()
                        || !settlements.existsByIdAndStatus(refund.getSettlementId(), SettlementStatus.SETTLED)) {
                    continue;
                }
                long unapplied = refund.getMerchantAmount() - offsets.amountReserved(refund.getId());
                if (unapplied <= 0) {
                    continue;
                }
                long applied = Math.min(available, unapplied);
                offsets.save(new SettlementOffset(refund.getId(), settlement.getId(), applied));
                available -= applied;
                if (available == 0) {
                    break;
                }
            }
        }
        settlement.reservePayout(available);
        return available;
    }
}

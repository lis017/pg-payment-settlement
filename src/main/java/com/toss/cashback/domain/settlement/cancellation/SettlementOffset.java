package com.toss.cashback.domain.settlement.cancellation;

import jakarta.persistence.*;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;

@Entity
@Table(name = "settlement_offsets", uniqueConstraints =
        @UniqueConstraint(name = "uk_offset_refund_settlement", columnNames = {"refund_id", "settlement_id"}))
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class SettlementOffset {
    @Id @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;
    @Column(nullable = false)
    private long refundId;
    @Column(nullable = false)
    private long settlementId;
    @Column(nullable = false)
    private long amount;

    SettlementOffset(long refundId, long settlementId, long amount) {
        this.refundId = refundId;
        this.settlementId = settlementId;
        this.amount = amount;
    }
}

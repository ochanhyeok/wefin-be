package com.solv.wefin.domain.trading.matching.outbox;

public enum OutboxStatus {
	/** 아직 보내지 않았거나, 보냈지만 SENT 로 바꾸기 전에 실패해 다시 보내야 하는 행 */
	PENDING,
	SENT,
	/** 재시도 상한을 넘긴 행. 더 보내지 않고 로그(ERROR)로 남긴다 */
	FAILED
}

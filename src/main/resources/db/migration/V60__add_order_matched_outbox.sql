-- 체결 알림 outbox
--
-- 전에는 체결이 커밋된 뒤(AFTER_COMMIT) 리스너가 WebSocket 으로 바로 보냈다. 커밋 직후 서버가 죽거나
-- 브로커 전송이 실패하면 알림이 로그만 남기고 사라졌다.
-- 이제 체결과 같은 트랜잭션에서 이 테이블에 한 줄을 남기고, 릴레이가 PENDING 행을 읽어 보낸 뒤 SENT 로 바꾼다.
-- 체결이 커밋됐으면 이 행도 커밋돼 있으므로, 발행은 서버가 죽어도 다음 릴레이에서 다시 시도된다.
--
-- 보낸 뒤 SENT 로 바꾸기 전에 죽으면 같은 알림이 한 번 더 나갈 수 있다(at-least-once).
-- 받는 쪽은 payload 의 eventId 로 중복을 거른다.
-- 접속하지 않은 사용자에게는 브로커가 메시지를 저장하지 않으므로, 재접속 시 체결 내역 조회로 맞춘다.
CREATE TABLE order_matched_outbox (
    outbox_id     BIGSERIAL    PRIMARY KEY,
    event_id      UUID         NOT NULL UNIQUE,       -- 알림에 실어 보내는 중복 제거 키
    user_id       UUID         NOT NULL,              -- 받을 사용자. 발행 시 주문·계좌를 다시 조회하지 않도록 기록 시점에 정한다
    order_no      UUID         NOT NULL,
    payload       JSONB        NOT NULL,
    status        VARCHAR(10)  NOT NULL DEFAULT 'PENDING',
    attempt_count INT          NOT NULL DEFAULT 0,
    next_attempt_at TIMESTAMPTZ NOT NULL DEFAULT now(), -- 실패하면 뒤로 미뤄 같은 행을 매 폴링마다 두드리지 않게 한다
    created_at    TIMESTAMPTZ  NOT NULL DEFAULT now(),
    sent_at       TIMESTAMPTZ,
    CONSTRAINT chk_order_matched_outbox_status CHECK (status IN ('PENDING', 'SENT', 'FAILED'))
);

-- 릴레이는 보낼 때가 된 PENDING 만 읽는다. 발행이 끝난 행이 쌓여도 인덱스는 대기 행만큼만 크다
CREATE INDEX idx_order_matched_outbox_pending ON order_matched_outbox (next_attempt_at, outbox_id) WHERE status = 'PENDING';

-- 7일 지난 SENT 행 정리용
CREATE INDEX idx_order_matched_outbox_sent_at ON order_matched_outbox (sent_at) WHERE status = 'SENT';

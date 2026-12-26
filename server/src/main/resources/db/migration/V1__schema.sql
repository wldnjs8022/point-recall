-- 지갑. 잔액은 적지 않는다. 봉투에 남은 돈을 더한 것이 잔액이다.
-- 한 사람의 돈을 움직이는 트랜잭션은 모두 이 줄부터 잠근다.
CREATE TABLE wallet (
    id bigint PRIMARY KEY
);

-- 지급 하나. plan_으로 시작하는 칸은 명단과 따로 사람이 손으로 적는 계획이다.
CREATE TABLE payout (
    id          bigint      GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    title       text        NOT NULL,
    plan_people int         NOT NULL CHECK (plan_people > 0),
    plan_total  bigint      NOT NULL CHECK (plan_total > 0),
    plan_each   bigint      NOT NULL CHECK (plan_each > 0),
    -- 1초에 이만큼에게만 준다. next_at은 다음 사람들에게 줄 수 있는 때다.
    per_second  int         NOT NULL CHECK (per_second > 0),
    next_at     timestamptz NOT NULL DEFAULT '-infinity',
    created_by  text        NOT NULL,
    created_at  timestamptz NOT NULL DEFAULT clock_timestamp(),
    -- 처음 열 명에게 준 때와 그 트랜잭션, 그 열 명. 비어 있으면 아직 아무도 받지 않았다.
    sampled_at      timestamptz,
    sampled_xact    xid8,
    sampled_wallets bigint[],
    CHECK (num_nulls(sampled_at, sampled_xact, sampled_wallets) IN (0, 3))
);

-- 명단. 고칠 때마다 새로 올리고 옛것은 남긴다. 적용한 것 가운데 번호가 가장 큰 것이 지금 명단이다.
CREATE TABLE roster (
    payout      bigint      NOT NULL REFERENCES payout,
    no          int         NOT NULL CHECK (no > 0),
    uploaded_by text        NOT NULL,
    uploaded_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    approved_by text,
    applied_at  timestamptz,
    PRIMARY KEY (payout, no),
    CHECK ((approved_by IS NULL) = (applied_at IS NULL)),
    -- 올린 사람이 스스로 승인하지 못한다.
    CHECK (approved_by <> uploaded_by)
);

CREATE TABLE roster_line (
    payout bigint NOT NULL,
    no     int    NOT NULL,
    -- 지갑이 없는 번호도 받아 두었다가 누가 잘못됐는지 알려 준다. 그래서 외래 키가 없다.
    wallet bigint NOT NULL,
    amount bigint NOT NULL CHECK (amount >= 0),
    PRIMARY KEY (payout, no, wallet),
    FOREIGN KEY (payout, no) REFERENCES roster
);

-- 한 사람의 맞는 돈만 고친 기록. 그때의 명단(no)에만 듣는다. 다음 명단을 적용하면 그 명단을 따른다.
CREATE TABLE correction (
    id     bigint      GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    payout bigint      NOT NULL,
    no     int         NOT NULL,
    wallet bigint      NOT NULL REFERENCES wallet,
    was    bigint      NOT NULL,
    due    bigint      NOT NULL CHECK (due >= 0),
    reason text        NOT NULL,
    by     text        NOT NULL,
    at     timestamptz NOT NULL DEFAULT clock_timestamp(),
    FOREIGN KEY (payout, no) REFERENCES roster
);
CREATE INDEX correction_of ON correction (payout, no, wallet, id);

-- 멈춤. 풀리지 않은 줄이 하나라도 있으면 그 지급은 멈춰 있다.
CREATE TABLE hold (
    id          bigint      GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    payout      bigint      NOT NULL REFERENCES payout,
    -- 지급이 달고 태어난 '시작 전'인가. 처음 열 명에게 준 다음에만 풀 수 있다.
    birth       boolean     NOT NULL DEFAULT false,
    reason      text        NOT NULL,
    placed_by   text        NOT NULL,
    placed_at   timestamptz NOT NULL DEFAULT clock_timestamp(),
    -- 멈추기 전에 시작한 일이 모두 끝난 것을 확인한 때. 이때부터 '멈췄다'고 답한다.
    quiet_at    timestamptz,
    released_by text,
    released_at timestamptz,
    -- '멈췄다'고 답할 때와 풀 때 이미 끝나 있던 트랜잭션들. 그 사이에 끝난 것이 이 지급의 돈을 움직였으면 샌 것이다(V2__audit.sql의 leak).
    quiet_snapshot    pg_snapshot,
    released_snapshot pg_snapshot,
    CHECK ((quiet_at IS NULL) = (quiet_snapshot IS NULL)),
    CHECK ((released_by IS NULL) = (released_at IS NULL)),
    CHECK ((released_at IS NULL) = (released_snapshot IS NULL))
);
CREATE INDEX hold_on ON hold (payout) WHERE released_at IS NULL;
CREATE INDEX hold_unsure ON hold (id) WHERE quiet_at IS NULL AND released_at IS NULL;

-- 지갑에 돈이 들어올 때마다 생기는 봉투. 돈을 움직이는 코드는 com.pointrecall.ledger.Ledger에만 있다.
CREATE TABLE envelope (
    id     bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    wallet bigint NOT NULL REFERENCES wallet,
    -- 이 돈을 준 지급. 비어 있으면 제 돈(충전했거나 남이 보내 준 돈)이다.
    payout bigint REFERENCES payout,
    due    bigint NOT NULL CHECK (due >= 0),               -- 맞는 돈
    given  bigint NOT NULL DEFAULT 0 CHECK (given >= 0),   -- 준 돈
    taken  bigint NOT NULL DEFAULT 0 CHECK (taken >= 0),   -- 되찾은 돈
    gone   bigint NOT NULL DEFAULT 0 CHECK (gone >= 0),    -- 나간 돈
    repaid bigint NOT NULL DEFAULT 0 CHECK (repaid >= 0),  -- 갚은 돈
    -- 아래 셋은 위의 다섯에서 나온다. 봉투를 맞춘다는 것은 남은 돈을 남아 있어야 할 돈으로 만드는 일이다.
    remaining bigint GENERATED ALWAYS AS (given - taken - gone) STORED CHECK (remaining >= 0),  -- 남은 돈
    keep      bigint GENERATED ALWAYS AS (greatest(due - gone, 0)) STORED,                      -- 남아 있어야 할 돈
    debt      bigint GENERATED ALWAYS AS (greatest(gone - due, 0)) STORED,                      -- 맞는 돈보다 더 쓴 돈
    -- 한 사람은 한 지급에서 봉투를 하나만 받는다.
    UNIQUE (payout, wallet)
);
-- 지갑에 보이는 봉투. 돈이 남았거나, 되찾아 갔거나, 갚을 돈이 있는 것이다. 다 쓴 봉투가 아무리 쌓여도 결제할 때 읽지 않는다.
CREATE INDEX envelope_seen ON envelope (wallet) WHERE remaining > 0 OR taken > 0 OR debt > repaid;
-- 남은 일. 돈이 나가야 하는 봉투와 되찾아야 하는 봉투. 두 색인에 봉투가 하나도 없으면 다 맞춘 것이다.
CREATE INDEX envelope_short ON envelope (payout, wallet) WHERE remaining < keep OR (repaid > debt AND remaining = keep);
CREATE INDEX envelope_over ON envelope (payout, wallet) WHERE remaining > keep;

-- 이용자의 요청. 같은 번호가 다시 오면 처음 결과를 돌려준다.
CREATE TABLE request (
    key       text        PRIMARY KEY CHECK (length(key) BETWEEN 1 AND 100),
    kind      text        NOT NULL CHECK (kind IN ('PAY', 'SEND', 'CANCEL', 'REPAY')),
    wallet    bigint      NOT NULL REFERENCES wallet,
    amount    bigint      NOT NULL CHECK (amount > 0),
    to_wallet bigint      REFERENCES wallet CHECK (to_wallet <> wallet),  -- 송금을 받는 사람
    payout    bigint      REFERENCES payout,                              -- 갚기: 어느 지급의 돈을 갚나
    cancels   text        UNIQUE REFERENCES request,                      -- 취소: 어느 결제를. 한 번만 취소한다
    at        timestamptz NOT NULL DEFAULT clock_timestamp(),
    CHECK ((kind = 'SEND') = (to_wallet IS NOT NULL)),
    CHECK ((kind = 'REPAY') = (payout IS NOT NULL)),
    CHECK ((kind = 'CANCEL') = (cancels IS NOT NULL))
);

-- 원장. 돈이 움직일 때마다 한 줄. 지갑 밖(회사, 가게)은 비워 둔다.
CREATE TABLE transfer (
    id      bigint      GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    request text        REFERENCES request,
    kind    text        NOT NULL,
    src     bigint      REFERENCES envelope,
    dst     bigint      REFERENCES envelope,
    amount  bigint      NOT NULL CHECK (amount > 0),
    at      timestamptz NOT NULL DEFAULT clock_timestamp(),
    -- 이 줄을 적은 트랜잭션의 번호
    xact    xid8        NOT NULL DEFAULT pg_current_xact_id(),
    -- 종류마다 나간 봉투와 들어간 봉투가 있어야 하는지가 정해져 있다.
    CHECK (CASE
        WHEN kind IN ('OPEN', 'GIVE', 'GIVE_BACK', 'CANCEL') THEN src IS NULL AND dst IS NOT NULL
        WHEN kind IN ('PAY', 'TAKE') THEN src IS NOT NULL AND dst IS NULL
        WHEN kind IN ('SEND', 'REPAY', 'REFUND') THEN src IS NOT NULL AND dst IS NOT NULL AND src <> dst
        ELSE false
    END)
);
CREATE INDEX transfer_request ON transfer (request);

CREATE FUNCTION refuse_change() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    RAISE EXCEPTION '원장은 고치거나 지울 수 없다. 반대로 움직이는 줄을 더한다.';
END $$;
CREATE TRIGGER transfer_append_only BEFORE UPDATE OR DELETE OR TRUNCATE ON transfer
    FOR EACH STATEMENT EXECUTE FUNCTION refuse_change();

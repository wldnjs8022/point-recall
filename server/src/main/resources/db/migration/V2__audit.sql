-- 대사와 검산. 봉투에 적힌 숫자를 믿지 않고 원장과 명단만으로 처음부터 다시 센다.
-- 서버(com.pointrecall.audit), 테스트, 실험이 모두 이것을 쓴다. psql에서도 부를 수 있다.

-- 원장에서 다시 센 봉투의 숫자.
CREATE VIEW ledger_sum AS
SELECT envelope, sum(given)::bigint AS given, sum(taken)::bigint AS taken, sum(gone)::bigint AS gone, sum(repaid)::bigint AS repaid
FROM transfer, LATERAL (VALUES
    (dst, CASE WHEN kind IN ('OPEN', 'GIVE', 'SEND', 'REFUND') THEN amount ELSE 0 END,
          CASE WHEN kind = 'GIVE_BACK' THEN -amount ELSE 0 END,
          CASE WHEN kind = 'CANCEL' THEN -amount ELSE 0 END,
          CASE WHEN kind = 'REPAY' THEN amount ELSE 0 END),
    (src, 0,
          CASE WHEN kind = 'TAKE' THEN amount ELSE 0 END,
          CASE WHEN kind IN ('PAY', 'SEND', 'REPAY') THEN amount ELSE 0 END,
          CASE WHEN kind = 'REFUND' THEN -amount ELSE 0 END)
) AS side (envelope, given, taken, gone, repaid)
WHERE envelope IS NOT NULL
GROUP BY envelope;

-- 지급마다, 사람마다 얼마가 맞나. 지금 명단의 금액이고, 그 뒤에 그 사람만 고쳤으면 고친 금액이다.
CREATE VIEW rightful AS
WITH current AS (
    SELECT payout, max(no) AS no FROM roster WHERE applied_at IS NOT NULL GROUP BY payout
), corrected AS (
    SELECT DISTINCT ON (payout, no, wallet) payout, no, wallet, due FROM correction ORDER BY payout, no, wallet, id DESC
)
SELECT l.payout, l.wallet, coalesce(x.due, l.amount) AS due
FROM current c
JOIN roster_line l ON l.payout = c.payout AND l.no = c.no
LEFT JOIN corrected x ON x.payout = l.payout AND x.no = l.no AND x.wallet = l.wallet;

-- 어긋난 것. 봉투는 원장, 명단과 같아야 하고 요청은 원장과 같아야 한다. 돈이 오가는 중에도 한 줄도 나오지 않아야 한다.
CREATE VIEW mismatch AS
SELECT e.payout, e.wallet, '원장' AS against,
       format('준 돈 %s, 되찾은 돈 %s, 나간 돈 %s, 갚은 돈 %s', coalesce(l.given, 0), coalesce(l.taken, 0), coalesce(l.gone, 0), coalesce(l.repaid, 0)) AS expected,
       format('준 돈 %s, 되찾은 돈 %s, 나간 돈 %s, 갚은 돈 %s', e.given, e.taken, e.gone, e.repaid) AS actual
FROM envelope e LEFT JOIN ledger_sum l ON l.envelope = e.id
WHERE e.given <> coalesce(l.given, 0) OR e.taken <> coalesce(l.taken, 0) OR e.gone <> coalesce(l.gone, 0) OR e.repaid <> coalesce(l.repaid, 0)
UNION ALL
SELECT coalesce(e.payout, r.payout), coalesce(e.wallet, r.wallet), '명단',
       coalesce(format('맞는 돈 %s', r.due), '명단에 없음'), coalesce(format('맞는 돈 %s', e.due), '봉투 없음')
FROM (SELECT payout, wallet, due FROM envelope WHERE payout IS NOT NULL) e FULL JOIN rightful r ON r.payout = e.payout AND r.wallet = e.wallet
WHERE e.due IS DISTINCT FROM r.due
UNION ALL
SELECT NULL, r.wallet, '요청', format('%s %s원', r.kind, r.amount), format('원장에는 %s원', coalesce(t.amount, 0))
FROM request r LEFT JOIN (SELECT request, sum(amount) AS amount FROM transfer GROUP BY request) t ON t.request = r.key
WHERE r.amount IS DISTINCT FROM t.amount;

-- 처음부터 맞게 줬다면 사람마다 얼마를 가졌을까(should). 원장에서 이용자가 한 일만 골라 더하고, 거기에 맞는 돈을 더한다. 되찾기와
-- 갚기는 보지 않는다. 봉투를 다 맞췄으면 지금 가진 돈에서 갚을 돈을 뺀 것(has)과 한 사람도 빠짐없이 같아야 한다.
CREATE VIEW right_world AS
WITH moved AS (
    SELECT e.wallet, sum(side.amount) AS amount
    FROM transfer t, LATERAL (VALUES
        (t.dst, CASE WHEN t.kind IN ('OPEN', 'SEND', 'CANCEL') THEN t.amount END),
        (t.src, CASE WHEN t.kind IN ('PAY', 'SEND') THEN -t.amount END)
    ) AS side (envelope, amount) JOIN envelope e ON e.id = side.envelope
    WHERE side.amount IS NOT NULL
    GROUP BY e.wallet
), rightly AS (
    SELECT wallet, sum(due) AS amount FROM rightful GROUP BY wallet
), now AS (
    SELECT wallet, sum(remaining - greatest(debt - repaid, 0)) AS amount, bool_and(remaining = keep AND repaid <= debt) AS settled
    FROM envelope GROUP BY wallet
)
SELECT w.id AS wallet, coalesce(n.amount, 0)::bigint AS has, (coalesce(m.amount, 0) + coalesce(r.amount, 0))::bigint AS should,
       coalesce(n.settled, true) AS settled
FROM wallet w LEFT JOIN now n ON n.wallet = w.id LEFT JOIN moved m ON m.wallet = w.id LEFT JOIN rightly r ON r.wallet = w.id;

-- "멈췄다"고 답한 때(quiet_at)부터 풀릴 때까지 그 지급의 봉투에서 움직인 돈. 한 줄도 나오지 않아야 한다.
-- 언제 적었는지가 아니라 언제 커밋했는지를 본다. 적어 놓고 늦게 커밋한 것이 바로 찾으려는 것이기 때문이다. 그래서 DB의 track_commit_timestamp가
-- 켜져 있어야 한다. 취소한 돈이 돌아오는 것은 괜찮다. 지급이 달고 태어난 첫 멈춤은 뺀다. 그 멈춤 아래에서 처음 열 명에게 준다.
CREATE VIEW leak AS
SELECT h.payout, h.id AS hold, e.wallet, t.kind, t.amount
FROM hold h
JOIN transfer t ON t.at BETWEEN h.quiet_at - interval '10 seconds' AND coalesce(h.released_at, 'infinity') + interval '10 seconds'
JOIN envelope e ON e.payout = h.payout AND e.id IN (t.src, t.dst)
WHERE h.id > (SELECT min(first.id) FROM hold first WHERE first.payout = h.payout)
  AND t.kind <> 'CANCEL' AND pg_xact_commit_timestamp(t.xmin) > h.quiet_at
  AND (h.released_at IS NULL OR pg_xact_commit_timestamp(t.xmin) < pg_xact_commit_timestamp(h.xmin));

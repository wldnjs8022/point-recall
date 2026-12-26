-- 시연에 쓸 10만 명. compose가 spring.flyway.locations에 이 폴더를 더할 때만 들어간다.
-- 7번이 화면에 나오는 민지다. 제 돈이 3,000원 있다. 다른 사람은 5,000원에서 50,000원까지 있다.
INSERT INTO wallet SELECT generate_series(1, 100000);

WITH opened AS (
    INSERT INTO envelope (wallet, due, given)
    SELECT id, amount, amount FROM wallet, LATERAL (SELECT CASE WHEN id = 7 THEN 3000 ELSE 5000 + id % 46 * 1000 END AS amount) own
    ORDER BY id
    RETURNING id, given
)
INSERT INTO transfer (kind, dst, amount) SELECT 'OPEN', id, given FROM opened;

ANALYZE wallet, envelope, transfer;

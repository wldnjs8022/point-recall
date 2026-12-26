#!/usr/bin/env bash
# docker compose로 띄운 서버 두 대에 HTTP로 사고 하나를 끝까지 겪게 한다. 돈을 되찾는 중에 서버 하나를 죽인다.
#   docker compose up -d --build --wait && scripts/smoke.sh
set -euo pipefail

api=${API:-http://localhost:8100/api}
run=$(date +%s)
people=20000

# post <경로> [JSON] [요청 번호]
post() {
  curl --fail-with-body -sS -X POST -H 'Content-Type: application/json' ${3:+-H "Idempotency-Key: $run-$3"} -d "${2:-{\}}" "$api$1"
}

get() {
  curl --fail-with-body -sS "$api$1"
}

# upload <지급> <명단을 만드는 awk 식>. 식에서 $1은 지갑 번호다.
upload() {
  seq "$people" | awk "{ print \$1 \",\" ($2) }" |
    curl --fail-with-body -sS -X POST -H 'Content-Type: text/csv' --data-binary @- "$api/payouts/$1/rosters?by=maker"
}

expect() {
  local what=$1 expected=$2 actual=$3
  if [[ $expected != "$actual" ]]; then
    echo "실패: $what 이(가) $expected 이어야 하는데 $actual 이다" >&2
    exit 1
  fi
  echo "확인: $what = $actual"
}

# wait_for <무엇> <지급의 모습에 물을 jq 조건>. 1분까지 기다린다.
wait_for() {
  for _ in $(seq 120); do
    if [[ $(get "/payouts/$payout" 2> /dev/null | jq "$2" 2> /dev/null) == true ]]; then
      echo "확인: $1"
      return
    fi
    sleep 0.5
  done
  echo "실패: 1분을 기다려도 되지 않는다: $1" >&2
  exit 1
}

payout=$(post /payouts "{\"title\": \"스모크 $run\", \"people\": $people, \"total\": ${people}0000, \"each\": 10000, \"perSecond\": 5000, \"by\": \"maker\"}" | jq .id)
expect "계획과 똑같은 명단의 문제" "[]" "$(upload "$payout" 10000 | jq -c .problems)"
birth=$(post "/payouts/$payout/rosters/1/apply" '{"by": "checker", "knowsOverlap": true}' | jq -c '.holds | map(.id)')
expect "처음에 받은 사람" 10 "$(post "/payouts/$payout/sample" | jq length)"
post "/payouts/$payout/release" "{\"by\": \"checker\", \"holds\": $birth}" > /dev/null
wait_for "2천 명이 받았다" '.received >= 2000'

before=$(get /wallets/8 | jq .usable)
post /wallets/8/payments '{"amount": 4000}' pay > /dev/null
post /wallets/8/payments '{"amount": 4000}' pay > /dev/null
expect "같은 결제를 두 번 보낸 8번이 쓴 돈" 4000 $((before - $(get /wallets/8 | jq .usable)))

hold=$(post "/payouts/$payout/holds" '{"reason": "smoke", "by": "watcher"}')
expect "멈췄다는 답" true "$(jq '.quietAt != null' <<< "$hold")"
expect "8번에게 남은 이벤트 돈이 묶였나" 6000 "$(get /wallets/8 | jq --argjson id "$payout" '.envelopes[] | select(.payout == $id) | .frozen')"

fixed=$(upload "$payout" '$1 % 10 < 3 ? 10000 : 0')
expect "고친 명단의 문제" "[]" "$(jq -c .problems <<< "$fixed")"
post "/payouts/$payout/rosters/2/apply" "{\"by\": \"checker\", \"holds\": [$(jq .id <<< "$hold")]}" > /dev/null
echo "되찾는 중에 app-1을 죽인다"
docker compose kill app-1 > /dev/null 2>&1
wait_for "남은 서버가 끝까지 맞췄다" '.unsettled == 0'
expect "8번이 갚을 돈" 4000 "$(get /wallets/8 | jq --argjson id "$payout" '.envelopes[] | select(.payout == $id) | .owed')"
expect "되찾은 돈 + 갚은 돈 + 갚을 돈 - 잘못 준 돈, 멈춘 뒤 움직인 돈" "0 0" \
  "$(get "/payouts/$payout" | jq -r '"\(.taken + .repaid + .owed - .wrong) \(.leaked)"')"
expect "처음부터 맞게 준 것과 다른 사람, 장부와 다른 봉투, 멈춘 뒤 움직인 돈" "0 0 0" \
  "$(get /check | jq -r '"\(.different) \(.mismatched) \(.leaked)"')"
docker compose up -d --wait app-1 > /dev/null 2>&1
echo "통과"

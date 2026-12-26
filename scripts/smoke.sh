#!/usr/bin/env bash
# docker compose로 갓 띄운 서버 두 대에 HTTP로 사고 하나를 끝까지 겪게 한다. 돈을 되찾는 중에 서버 하나를 죽인다.
#   docker compose down -v && docker compose up -d --build --wait && scripts/smoke.sh
set -euo pipefail

api=${API:-http://localhost:8100/api}
run=$(date +%s)
people=100000

# post <경로> [JSON] [요청 번호]
post() {
  curl --fail-with-body -sS -X POST -H 'Content-Type: application/json' ${3:+-H "Idempotency-Key: $run-$3"} -d "${2:-{\}}" "$api$1"
}

# 서버가 막 죽었을 때는 프록시가 504를 한 번 줄 수 있다. 읽기만 하므로 다시 묻는다.
get() {
  curl --fail -sS --retry 5 "$api$1"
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

# wait_for <무엇> <지급의 모습에 물을 jq 조건> [쉬는 초]. 1분까지 기다린다.
wait_for() {
  local end=$((SECONDS + 60))
  while ((SECONDS < end)); do
    if [[ $(get "/payouts/$payout" 2> /dev/null | jq "$2" 2> /dev/null) == true ]]; then
      echo "확인: $1"
      return
    fi
    sleep "${3:-0.5}"
  done
  echo "실패: 1분을 기다려도 되지 않는다: $1" >&2
  exit 1
}

# 먼저 나간 지급이 있으면 8번 지갑의 돈도, 검산에 드는 사람도 달라진다.
earlier=$(get /payouts)
if [[ $earlier != "{}" ]]; then
  echo "지급이 이미 있다. DB를 비우고 다시 띄운 다음에 돌린다: docker compose down -v" >&2
  exit 1
fi

payout=$(post /payouts "{\"title\": \"스모크 $run\", \"people\": $people, \"total\": ${people}0000, \"each\": 10000, \"perSecond\": 20000, \"by\": \"maker\"}" | jq .id)
expect "계획과 똑같은 명단의 문제" "[]" "$(upload "$payout" 10000 | jq -c .problems)"
birth=$(post "/payouts/$payout/rosters/1/apply" '{"by": "checker"}' | jq -c '.holds | map(.id)')
expect "처음에 받은 사람" 10 "$(post "/payouts/$payout/sample" | jq length)"
post "/payouts/$payout/release" "{\"by\": \"checker\", \"holds\": $birth}" > /dev/null
wait_for "8만 명이 받았다" '.received >= 80000'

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
app=$(docker compose ps -q app-1)
wait_for "되찾기 시작했다" '.taken > 0' 0
docker kill "$app" > /dev/null
echo "app-1을 죽였다"
wait_for "남은 서버가 끝까지 맞췄다" '.unsettled == 0'
# 정말 되찾는 도중에 죽었는지는 원장에 적힌 때로 본다.
later=$(docker compose exec -T db psql -U recall -Atc \
  "SELECT count(*) FROM transfer WHERE kind = 'TAKE' AND at > '$(docker inspect -f '{{.State.FinishedAt}}' "$app")'")
echo "app-1이 죽은 뒤에 되찾은 사람: $later"
expect "되찾는 도중에 죽었나" true "$( ((later > 0)) && echo true || echo false)"
expect "8번이 갚을 돈" 4000 "$(get /wallets/8 | jq --argjson id "$payout" '.envelopes[] | select(.payout == $id) | .owed')"
expect "되찾은 돈 + 갚은 돈 + 갚을 돈 - 잘못 준 돈" 0 "$(get "/payouts/$payout" | jq '.taken + .repaid + .owed - .wrong')"
# 아직 맞추는 중인 사람은 검산에서 빠진다. 아무도 견주지 않고 0이 나온 것이 아닌지부터 본다.
check=$(get /check)
expect "이 지급의 사람을 모두 견줬나" true "$(jq ".people >= $people" <<< "$check")"
expect "처음부터 맞게 준 것과 다른 사람, 원장이나 명단과 다른 봉투, 멈췄다고 답한 뒤 나가거나 쓰인 돈" "0 0 0" \
  "$(jq -r '"\(.different) \(.mismatched) \(.leaked)"' <<< "$check")"
docker compose up -d --wait app-1 > /dev/null 2>&1
echo "통과"

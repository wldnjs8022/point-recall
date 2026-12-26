#!/usr/bin/env python3
"""CSV를 읽어 README.md의 표를 채운다. 문서에 숫자를 손으로 옮겨 적지 않으려고 쓴다.

    python3 docs/results/summary.py

README.md에서 <!-- 이름 -->과 <!-- 끝 --> 사이를 새로 쓴다. 다시 돌려도 달라지는 것이 없는지는 CI가 본다.
"""
import csv
import re
from pathlib import Path
from statistics import median

HERE = Path(__file__).parent

# 표에 나오는 차례. 나머지는 CSV에 처음 나온 차례다.
ORDER = [
    "멈추지 않음", "Spring Batch의 stop()으로 지급만 멈추기", "표시하고 바로 답하기", "봉투마다 적기(한꺼번에)", "봉투마다 적기(500개씩)",
    "지급 줄을 함께 잠그기(FOR SHARE)", "권고 잠금을 얻은 다음에 적기", "적은 다음에 앞선 트랜잭션을 모두 기다리기(pg_snapshot_xmin)",
    "적은 다음에 권고 잠금으로 기다리기", "적은 다음에 지갑을 잠근 트랜잭션만 기다리기(이 서버)",
    "더 주는 것만 멈춘다", "받은 사람의 지갑을 통째로 얼린다", "그 지급이 준 봉투만 얼린다(이 서버)",
    "멈춤을 보지 않는다", "멈춤을 본다(이 서버)", "멈춤을 보고 지급마다 권고 잠금도 쥔다",
]


def rows(name, **only):
    """[only]에 맞는 줄만. 열 이름의 빈칸은 _로 적는다."""
    with open(HERE / f"{name}.csv", encoding="utf-8") as file:
        return [row for row in csv.DictReader(file) if all(row[column.replace("_", " ")] == value for column, value in only.items())]


def number(value):
    if abs(value) >= 100 or value == int(value):
        return f"{value:,.0f}"
    return f"{value:.1f}" if abs(value) >= 1 else f"{value:.2f}"


def middle(found, column):
    """가운데 값(가장 작은 값 ~ 가장 큰 값). 모두 같으면 하나만 적는다."""
    values = [float(row[column]) for row in found]
    low, high = min(values), max(values)
    return number(low) if low == high else f"{number(median(values))} ({number(low)} ~ {number(high)})"


def table(head, lines, names=1):
    """앞의 [names]칸은 이름이라 왼쪽에, 나머지는 숫자라 오른쪽에 맞춘다."""
    return "\n".join("| " + " | ".join(line) + " |" for line in [head, ["---"] * names + ["---:"] * (len(head) - names), *lines])


def ways(found, key):
    """[key]가 같은 줄끼리 모은다."""
    groups = {}
    for row in found:
        groups.setdefault(row[key], []).append(row)
    return sorted(groups.items(), key=lambda group: ORDER.index(group[0]) if group[0] in ORDER else -1)


def compare(found, key, columns):
    return table([key] + columns, [[bold(way)] + [middle(group, column) for column in columns] for way, group in ways(found, key)])


def bold(way):
    return f"**{way}**" if "이 서버" in way else number(int(way)) if way.isdigit() else way


def hundred():
    lines = []
    for way, presses in ways(rows("stop-hundred"), "방법"):
        leaked = [int(press["답한 뒤 나가거나 쓰인 돈(원)"]) for press in presses]
        lines.append([bold(way), f"{len(presses)}번 가운데 {sum(money > 0 for money in leaked)}번", number(max(leaked)), middle(presses, "답까지(ms)")])
    return table(["방법", "답한 뒤에 돈이 나가거나 쓰인 적", "가장 많았을 때(원)", "답까지(ms)"], lines)


def crowd():
    lines = []
    for customers, all_presses in ways(rows("stop-crowd"), "한꺼번에 결제하는 손님"):
        for pool, presses in ways(all_presses, "멈춤이 쓰는 연결"):
            answers = [press["답"] for press in presses]
            silent = ["멈추지 못했다", "멈췄지만 답하지 못했다"]
            answered = [press for press in presses if press["답"] not in silent]
            lines.append([bold(customers), bold(pool), str(len(presses)), *(str(answers.count(answer)) for answer in silent),
                          middle(answered, "답까지(ms)") if answered else "-"])
    return table(["한꺼번에 결제하는 손님", "멈춤이 쓰는 연결", "누른 횟수", "멈추지 못했다", "멈췄지만 답하지 못했다", "답까지(ms)"], lines, names=2)


def unrelated():
    """이 지급과 상관없는 일을 얼마나 기다리나. 답까지 걸린 시간(ms)만 나란히 적는다."""
    works = ["상관없는 사람의 굳은 결제(1.5초)", "상관없는 긴 쓰기(3초)"]
    found = [row for row in rows("stop") if row["누를 때 돌던 긴 일"] in works]
    return table(["방법"] + works, [
        [bold(way)] + [middle([row for row in group if row["누를 때 돌던 긴 일"] == work], "답까지(ms)") for work in works]
        for way, group in ways(found, "방법")])


def every(name, columns, names=1):
    """줄마다 그대로. [columns]는 CSV의 열 이름이거나 (문서에 쓸 이름, CSV의 열 이름)이다."""
    columns = [column if isinstance(column, tuple) else (column, column) for column in columns]
    cell = lambda text: number(float(text)) if re.fullmatch(r"[\d.]+", text) else text
    return table([title for title, _ in columns], [[cell(row[column]) for _, column in columns] for row in rows(name)], names)


def million():
    """10만 명, 50만 명, 끝난 때만. 10만 명마다 잰 것은 CSV에 있다."""
    before, now, vacuumed = ({(row["일"], row["사람"]): row["걸린 시간(초)"] for row in found} for found in (
        rows("million-before"), rows("million", 곁에서_도는_것="대사"), rows("million", 곁에서_도는_것="1초마다 VACUUM")))
    last = {work: people for work, people in now}
    return table(["일", "사람", "고치기 전(초)", "지금(초)", "지금, 대사 대신 1초마다 VACUUM(초)"], [
        [work, number(round(int(people), -2))] + [times.get((work, people), "-") for times in (before, now, vacuumed)]
        for work, people in now if people in ("100000", "500000", last[work])])


def cost():
    columns = ["1초에 끝낸 결제", "가운데 결제 시간(ms)", "그 가운데 지갑을 잠그고 봉투를 고르는 시간(ms)"]
    return table(["지갑의 이벤트 봉투", "결제가 하는 일"] + columns, [
        [envelopes, bold(way)] + [middle(group, column) for column in columns]
        for envelopes in ("1", "10", "100") for way, group in ways(rows("cost", 지갑의_이벤트_봉투=envelopes), "결제가 하는 일")], names=2)


def orders():
    found = rows("orders")
    total, waited, refused = (sum(int(row[column]) for row in found) for column in ("순서", "기다린 순서", "거절이 있던 순서"))
    return f"짝 {len(found)}개에서 모두 {total:,}가지 순서를 돌렸다. 그 가운데 {waited:,}가지에서 잠금을 기다렸고, {refused:,}가지에서 한쪽이 거절됐다. 틀린 순서는 없었다."


TABLES = {
    "한 번 누르기": lambda: compare(rows("stop", 누를_때_돌던_긴_일="없음"), "방법", ["답까지(ms)", "답한 뒤 더 받은 사람", "답한 뒤 더 쓰인 돈(원)", "누른 뒤 더 쓰인 돈(원)"]),
    "굳은 결제": lambda: compare(rows("stop", 누를_때_돌던_긴_일="커밋 직전에 굳은 결제(1.5초)"), "방법", ["답까지(ms)", "답한 뒤 더 쓰인 돈(원)", "받은 사람의 가장 긴 결제(ms)", "못 끝낸 결제"]),
    "상관없는 일": unrelated,
    "백 번 누르기": hundred,
    "몰릴 때": crowd,
    "백만 명": lambda: compare(rows("stop-million"), "방법", ["답까지(ms)", "누른 뒤 더 쓰인 돈(원)", "받은 사람의 가장 긴 결제(ms)", "못 끝낸 결제"]),
    "얼리기": lambda: compare(rows("freeze"), "얼리는 것", [
        "알아챈 뒤에 더 쓰인 잘못 준 돈(원)", "갚을 돈이 생긴 사람", "제 돈이 있는데 거절당한 사람", "고친 명단부터 다 되찾기까지(ms)"]),
    "죽이기": lambda: every("kill", ["판", "죽인 횟수", "끝낸 요청", "답을 못 받거나 503을 받아 다시 보낸 요청", "그 가운데 이미 처리돼 있던 요청", "장부와 다른 사람", "원장과 다른 봉투", "멈췄다고 답한 뒤 나가거나 쓰인 돈(원)"], names=0),
    "멈춤을 보는 값": cost,
    "대사": lambda: compare(rows("audit"), "원장의 줄", ["대사 한 번(ms)"]),
    "커지면": million,
    "순서": orders,
    "심은 버그": lambda: every("planted-bugs", ["심은 버그", "겹친 일", "틀린 순서", "모든 순서"], names=2),
    "사고": lambda: every("incidents", ["사고", "넣은 것", "걸린 곳", "나간 돈(원)"], names=3),
}


if __name__ == "__main__":
    readme = HERE / "README.md"
    text = readme.read_text(encoding="utf-8")
    filled = re.sub(r"<!-- (?!끝)(.+?) -->\n.*?<!-- 끝 -->", lambda found: f"<!-- {found[1]} -->\n{TABLES.pop(found[1])()}\n<!-- 끝 -->", text, flags=re.S)
    readme.write_text(filled, encoding="utf-8")
    print("표를 채웠다." + (f" README.md에 자리가 없는 표: {', '.join(TABLES)}" if TABLES else ""))

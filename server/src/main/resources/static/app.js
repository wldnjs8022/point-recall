// 화면은 규칙을 모른다. 0.5초마다 지급과 지갑을 읽어 그리고, 버튼은 API를 부르기만 한다.

import { BLUE, Crowd, EMPTY, INK, SPENT, TAKEN } from './crowd.js';

const POLL_MS = 500;
const MINJI = 7;
const PEOPLE = 100_000;
const EACH = 10_000;
const PLAN = { title: '첫 구매 축하 1만 원', people: PEOPLE, total: PEOPLE * EACH, each: EACH, perSecond: 8_000, by: '담당자' };
const STOPPER = '당직자'; // 멈춤을 누르는 사람
const ROWS = 6; // 아래 두 표에 보이는 줄

// 열에 셋쯤만 첫 구매 고객이다. 번호를 섞어서 고르므로 번호만 봐서는 누구인지 알 수 없다. 민지는 아니다.
// 처음에 올리는 명단은 그 조건을 빠뜨려서 모두에게 준다. 계획도 같은 조건을 빠뜨리고 적어서 견줘도 똑같다.
const mix = n => Math.imul(n ^ n >>> 15, 0x45d9f3b);
const isFirst = wallet => (mix(mix(wallet)) >>> 8) % 10 < 3;
const roster = amount => Array.from({ length: PEOPLE }, (_, i) => `${i + 1},${amount(i + 1)}`).join('\n');
const WRONG = () => roster(() => EACH);
const FIXED = () => roster(wallet => (isFirst(wallet) ? EACH : 0));

const $ = id => document.getElementById(id);
const number = n => n.toLocaleString('ko-KR');
const won = n => `${number(n)}원`;
const people = n => `${number(n)}명`;
const clock = at => new Date(at).toTimeString().slice(0, 8);
/** 사람이 적은 글을 HTML에 넣을 때 쓴다. */
const safe = text => String(text).replace(/[&<>"']/g, c => `&#${c.charCodeAt()};`);

const written = new Map();
/** 달라졌을 때만 쓴다. 같은 것을 0.5초마다 다시 쓰면 골라 둔 글이 풀리고, 누르던 링크는 눌리지 않고, 화면을 읽어 주는 프로그램은 되풀이해 읽는다. */
function write(id, html) {
  if (written.get(id) === html) return;
  written.set(id, html);
  $(id).innerHTML = html;
}

/** 큰 금액도 끝자리까지 읽는다. 2억 6,508만 5,000원. 만 원 아래를 버리면 되찾을 돈과 이미 쓴 돈을 더해도 잘못 나간 돈이 되지 않는다. */
function man(n) {
  const [eok, rest, last] = [Math.floor(n / 1e8), Math.floor((n % 1e8) / 1e4), n % 1e4];
  const big = [eok && `${number(eok)}억`, rest && `${number(rest)}만`].filter(Boolean).join(' ');
  if (!big) return won(last);
  return last ? `${big} ${won(last)}` : `${big} 원`;
}

const state = {
  id: null,
  over: 0, // '처음부터 다시'로 끝낸 지급
  view: null,
  people: null, // 한 사람에 숫자 하나. 뜻은 DemoController에 있다
  ten: null, // 처음 10명
  checked: null, // 마지막에 올린 명단을 살펴본 것
  checkedAt: null, // 어느 명단을 어느 멈춤에서 살펴봤나
  proof: null, // 검산한 결과
  paid: null, // 민지가 방금 산 것의 번호
  busy: false,
  error: '',
};

async function api(method, path, body, headers = {}) {
  const csv = typeof body === 'string';
  const response = await fetch(`/api${path}`, {
    method,
    headers: { ...(body && { 'Content-Type': csv ? 'text/csv' : 'application/json' }), ...headers },
    body: csv ? body : body && JSON.stringify(body),
    cache: 'no-store',
  }).catch(() => { throw new Error('서버에 닿지 않습니다'); });
  const text = await response.text();
  // 서버가 모두 내려가 있으면 nginx가 HTML로 답한다.
  const answer = response.headers.get('Content-Type')?.includes('json') ? JSON.parse(text) : text;
  if (!response.ok) throw new Error(answer.problems?.map(p => p.message).join('. ') ?? answer.message ?? `서버가 ${response.status}로 답했습니다`);
  return answer;
}

// ---- 지급을 맡은 사람

/** 지금 어디까지 왔나. 지급의 모습만 보고 정하므로 화면을 새로 열어도 이어서 할 수 있다. */
function stage() {
  const { view } = state;
  if (!view) return 'plan';
  const waiting = view.rosters.length > 0 && !view.rosters.at(-1).appliedAt;
  if (applied() === 0) return waiting ? 'uploaded' : 'plan';
  if (stops().length > 0) return waiting ? 'fixed' : 'stopped';
  if (view.received === 0) return 'approved';
  if (view.holds.length > 0) return 'ten';
  if (applied() === 1) return view.received < view.people ? 'giving' : 'given';
  if (view.unsettled > 0) return 'taking';
  return state.proof ? 'proved' : 'settled';
}

/** 적용한 명단의 수. 둘째부터는 고친 명단이다. */
const applied = () => state.view.rosters.filter(roster => roster.appliedAt).length;
/** 사람이나 대사가 건 멈춤. 지급이 달고 태어난 '시작 전'은 뺀다. 그것은 '나머지도 주기'로만 푼다. */
const stops = () => state.view.holds.filter(hold => !hold.birth);
const ids = holds => holds.map(hold => hold.id);
const payout = path => `/payouts/${state.id}${path}`;
const lastRoster = () => state.view.rosters.at(-1).no;

/** 이 화면에서 가장 늦게 만든 지급을 이어서 본다. 화면을 새로 열었거나, 다른 창에서 먼저 시작했을 때 그렇다. */
async function follow() {
  if (state.id !== null) return;
  const mine = Object.entries(await api('GET', '/payouts')).filter(([, title]) => title === PLAN.title);
  const last = Math.max(0, ...mine.map(([id]) => Number(id)));
  if (state.id === null && last > state.over) state.id = last;
}

/** 명단을 올리면 서버가 바로 살펴보고 답한다. */
async function look(roster) {
  Object.assign(state, { checked: await api('POST', payout('/rosters?by=%EB%8B%B4%EB%8B%B9%EC%9E%90'), roster), checkedAt: null });
}

const does = {
  async upload() {
    const mine = state.id;
    await follow();
    if (state.id !== mine) return; // 다른 화면에서 막 시작했다. 하나 더 만들지 않고 그것을 본다.
    state.id ??= (await api('POST', '/payouts', PLAN)).id;
    await look(WRONG());
  },
  approve: () => api('POST', payout(`/rosters/${lastRoster()}/apply`), { by: '승인자' }),
  async ten() { state.ten = await api('POST', payout('/sample')); },
  start: () => api('POST', payout('/release'), { by: '승인자', holds: ids(state.view.holds) }),
  stop: () => api('POST', payout('/holds'), { reason: '재구매 고객이 받았다', by: STOPPER }),
  release: () => api('POST', payout('/release'), { by: '승인자', holds: ids(stops()) }),
  fix: () => look(FIXED()),
  apply: () => api('POST', payout(`/rosters/${lastRoster()}/apply`), { by: '승인자', holds: ids(stops()) }),
  async check() { state.proof = await api('GET', '/check'); },
  async again() { Object.assign(state, { id: null, over: state.id, view: null, people: null, ten: null, checked: null, proof: null }); },
};

/** 단계마다 하는 말(제목과 그 아래 글)과 누를 것. 누를 것에는 누가 누르는지도 적는다. 올린 사람은 승인하지 못한다. */
const stages = {
  plan: {
    say: () => ['10만 명에게 1만 원씩, 모두 10억 원을 줍니다', '사람이 따로 적은 계획입니다. 명단을 올리면 서버가 이 계획과 견줍니다.'],
    go: ['명단 올리기', 'upload', PLAN.by],
  },
  uploaded: {
    say: () => (state.checked.problems.length
      ? ['명단이 계획과 다릅니다', state.checked.problems.map(problem => safe(problem.message)).join('<br>')]
      : ['명단이 계획과 똑같습니다', `둘 다 '첫 구매 고객에게만'이라는 조건을 빠뜨려서, 서버는 틀린 줄 모릅니다.`]),
    go: ['승인하기', 'approve', '승인자'],
  },
  approved: {
    say: () => ['먼저 10명에게만 줍니다', '사람이 보고 풀어야 나머지에게 나갑니다.'],
    go: ['처음 10명에게 주기', 'ten'],
  },
  ten: {
    say: () => ['10명이 받았습니다', `${whoGot(state.ten ?? [])}. 나머지를 풀기 전까지는 쓸 수 없습니다.`],
    go: ['나머지도 주기', 'start', '승인자'],
  },
  giving: {
    say: () => [`${people(wronged())}이 잘못 받았습니다`, '첫 구매 고객에게만 줄 1만 원이 재구매 고객에게도 나가고 있습니다. 점 하나가 한 사람입니다.'],
    go: ['멈추기', 'stop', STOPPER],
  },
  given: {
    say: () => [`${people(wronged())}이 잘못 받았습니다`, '첫 구매 고객에게만 줄 1만 원이 재구매 고객에게도 모두 나갔습니다. 점 하나가 한 사람입니다.'],
    go: ['멈추기', 'stop', STOPPER],
  },
  stopped: {
    say: () => (stoppedIn() === null
      ? ['새로 나가지 않게 막았습니다', '누르기 전에 시작한 지급과 결제가 끝나기를 기다립니다.' + othersHolds()]
      : [`${stoppedIn()}초 만에 멈췄습니다`, '나간 1만 원은 묶여서 못 씁니다. 원래 있던 돈은 계속 씁니다. 누가 잘못 받았는지는 이제부터 가립니다.' + othersHolds()]),
    go: ['고친 명단 올리기', 'fix', PLAN.by], other: ['되찾지 않고 풀기', 'release'],
  },
  fixed: {
    say: () => {
      const { takeBack, owing, refund, give } = state.checked.preview;
      return [`고친 명단을 적용하면 ${man(takeBack.amount)}을 되찾습니다`, [
        owing.people && `이미 쓴 ${man(owing.amount)}은 ${people(owing.people)}이 갚을 돈으로 남습니다.`,
        refund.people && `이미 갚은 ${man(refund.amount)}은 ${people(refund.people)}에게 돌려줍니다.`,
        give.people && `못 받은 ${people(give.people)}에게는 마저 줍니다.`,
      ].filter(Boolean).join(' ') + othersHolds()];
    },
    go: ['적용하기', 'apply', '승인자'], other: ['되찾지 않고 풀기', 'release'],
  },
  taking: {
    say: () => [right.some(person => state.people[person] === '0') ? '잘못 준 돈은 되찾고, 못 준 돈은 마저 줍니다' : '잘못 준 돈을 되찾고 있습니다',
      '맞게 받은 돈은 바로 풀렸습니다.'],
  },
  settled: {
    say: view => ['되찾을 수 있는 돈은 다 되찾았습니다', view.owing
      ? `이미 쓴 ${man(view.owed)}은 ${people(view.owing)}이 갚을 돈으로 남았습니다. <a href="/api${payout('/owing')}" download="owing.csv">갚을 사람 명단 받기</a>`
      : '갚을 돈이 남은 사람은 없습니다.'],
    go: ['검산하기', 'check'],
  },
  proved: {
    say: view => {
      const { people: all, different, leaked, mismatched } = state.proof;
      return [different ? `${people(different)}이 처음부터 제대로 준 것과 다릅니다` : `${people(all)} 모두 처음부터 제대로 준 것과 같습니다`,
        (view.owing ? '이미 쓴 사람은 가진 돈에서 갚을 돈을 빼고 견줬습니다. ' : '')
          + `멈춘 뒤에 샌 돈 ${won(leaked)}, 원장과 어긋난 기록 ${number(mismatched)}개.`];
    },
    go: ['처음부터 다시', 'again'],
  },
};

/** 받으면 안 되는데 받은 사람. 지급과 그림은 따로 읽으므로, 그림에 찍힌 사람을 세야 그림과 맞는다. */
const wronged = () => wrong.filter(person => state.people[person] !== '0').length;

/** 처음 받은 사람들. 1, 2, 3번 10,000원 */
const whoGot = ten => Object.entries(Object.groupBy(ten, ({ amount }) => amount))
  .map(([amount, who]) => `${who.map(({ wallet }) => wallet).join(', ')}번 ${won(Number(amount))}`).join(', ');

/** 멈춤을 걸고 나서, 누르기 전에 시작한 일이 모두 끝난 것을 확인하기까지 걸린 초. 아직이면 null이다. 실제보다 빠르게 적지 않도록 1밀리초 아래는 올린다. */
function stoppedIn() {
  const { placedAt, quietAt } = stops()[0];
  return quietAt ? (Math.max(1, Math.ceil((micros(quietAt) - micros(placedAt)) / 1_000)) / 1_000).toFixed(3) : null;
}

/** 서버는 마이크로초까지 적되 끝자리 0은 떼고 보낸다. Date는 밀리초 아래를 버려서 따로 읽는다. */
const micros = at => Date.parse(at) * 1_000 + Number((at.match(/\.\d{3}(\d{1,3})/)?.[1] ?? '').padEnd(3, '0'));

/** '적용하기'와 '되찾지 않고 풀기'는 다른 사람이 건 멈춤까지 함께 푼다. 그런 것이 있으면 누가 왜 걸었는지 모두 보여 준다. */
const othersHolds = () => stops().filter(hold => hold.placedBy !== STOPPER)
  .map(({ placedAt, placedBy, reason }) => `<br>${clock(placedAt)} <b>${safe(placedBy)}</b> ${safe(reason)}`).join('');

function drawDesk() {
  const { say, go, other } = stages[stage()];
  const [title, more] = say(state.view);
  tell(title, more);
  news(stage(), title);
  label($('go'), go);
  $('go').classList.toggle('stop', go?.[1] === 'stop');
  label($('other'), other);
}

function tell(title, more) {
  write('say', `<h1>${title}</h1><p>${more}</p>` + (state.error ? `<p class="bad">${safe(state.error)}</p>` : ''));
}

/** 누르지 않았는데 단계가 바뀌면 화면을 읽어 주는 프로그램에 제목을 한 번 들려준다. 지급하는 동안에는 제목의 숫자가 계속 바뀌어서, 제목을 그대로 들려주면 끝이 없다. */
function news(now, title) {
  if (news.last && news.last !== now && !state.busy) write('news', title);
  news.last = now;
}

function label(button, action) {
  button.hidden = !action;
  // 하는 일이나 풀 멈춤이 바뀌면 1초 동안 눌리지 않게 한다. 급해서 두 번 누르면 두 번째는 방금 바뀐 버튼을 누르게 된다.
  const what = action ? `${action[1]} ${ids(state.view?.holds ?? [])}` : '';
  if (button.dataset.what !== what) {
    button.dataset.what = what;
    button.dataset.since = Date.now();
  }
  wake(button);
  const [name, does, by] = action ?? ['', ''];
  button.dataset.does = does;
  write(button.id, (by ? `<small>${by}가</small> ` : '') + name);
}

/** 눌러도 되지 않는 동안에도 Tab으로는 닿게 disabled를 쓰지 않는다. 쓰면 '멈추기'가 뜨자마자 Tab을 누른 사람은 그것을 건너뛰고 결제 버튼에 닿는다. */
const wake = button => { button.ariaDisabled = state.busy || Date.now() - button.dataset.since < 1_000; };
const asleep = button => button.ariaDisabled === 'true';

// 화면을 다시 그릴 때만 켜면, 버튼이 바뀌자마자 서버를 읽지 못하게 됐을 때 꺼진 채로 남는다. 읽지는 못해도 멈출 수는 있을지 모른다.
setInterval(() => [$('go'), $('other')].forEach(wake), 200);

// 그 1초 동안 또 누르면 그때부터 다시 센다. 멈춤을 마구 눌러도 다음 단계까지 가지 않는다.
addEventListener('pointerdown', ({ target }) => {
  if (asleep(target) && target.dataset.does !== 'stop') target.dataset.since = Date.now();
}, true);

for (const button of [$('go'), $('other')]) {
  button.addEventListener('click', async () => {
    if (asleep(button)) return;
    Object.assign(state, { busy: true, error: '' });
    $('answer').textContent = '';
    write('news', '');
    drawDesk();
    let read = true;
    try {
      await does[button.dataset.does]();
      read = await refresh().then(() => true, () => false);
    } catch (error) {
      state.error = error.message;
    }
    state.busy = false;
    drawDesk();
    // 누른 일은 됐다. 읽기만 실패한 것을 누른 일이 실패한 것처럼 적지 않는다.
    if (!read) unread();
    // 자판으로 누르는 사람이 바뀐 버튼을 이어서 누르지 않고 할 말부터 읽게 한다.
    if ([button, document.body].includes(document.activeElement)) $('say').focus();
  });
}

// ---- 10만 명

const everyone = Array.from({ length: PEOPLE }, (_, i) => i); // 지갑 번호보다 1 작다
const right = everyone.filter(person => isFirst(person + 1));
const wrong = everyone.filter(person => !isFirst(person + 1));
const crowd = new Crowd([{ canvas: $('right-dots'), people: right }, { canvas: $('wrong-dots'), people: wrong }], () => { $('pin').dataset.color = crowd.shown[MINJI - 1]; });
$('right-all').textContent = people(right.length);
$('wrong-all').textContent = people(wrong.length);

function drawCrowd() {
  const { view } = state;
  const all = state.people ?? '0'.repeat(PEOPLE);
  const held = !!view?.holds.length;
  const given = held ? BLUE : INK;
  const next = new Uint8Array(PEOPLE);
  const paint = (who, colors) => { for (const person of who) next[person] = colors[all[person]]; };
  paint(right, [EMPTY, given, given, BLUE, TAKEN, SPENT]);
  paint(wrong, [EMPTY, given, SPENT, BLUE, TAKEN, SPENT]); // 받으면 안 되는 사람이 쓴 돈은 되찾지 못한다.
  crowd.turn(next, held);

  const count = (who, codes) => who.reduce((sum, person) => sum + codes.includes(all[person]), 0);
  const line = (name, n, color) => `<li>${name} <b class="${n ? color : ''}">${people(n)}</b></li>`;
  const got = who => (held && view.received ? line('묶임', count(who, '12345'), 'frozen') : line('받음', count(who, '12345'), ''));
  const fixed = !!view && applied() > 1;
  write('right', got(right));
  write('wrong', fixed
    ? line('다 되찾음', count(wrong, '4'), 'taken') + line('갚을 돈 남음', count(wrong, '5'), 'spent')
    : got(wrong) + line('그중 이미 씀', count(wrong, '25'), 'spent'));
  layout();
}

/** 점의 크기를 화면 너비에 맞추고, 민지의 점을 지갑과 잇는다. */
function layout() {
  const { width, top } = $('field').getBoundingClientRect();
  const now = `${width} ${devicePixelRatio}`;
  if (now !== layout.last) crowd.layout(width);
  layout.last = now;
  const minji = crowd.top(MINJI - 1);
  $('pin').style.top = `${minji}px`;
  $('pin').style.setProperty('--down', `${$('wallet').getBoundingClientRect().top - top - minji}px`);
}
new ResizeObserver(layout).observe($('field'));

// ---- 민지

function drawWallet(wallet) {
  write('usable', won(wallet.usable));
  // 예전 지급은 돈이나 갚을 돈이 남은 것만 보여 준다.
  const shown = wallet.envelopes.filter(envelope => envelope.payout === state.id || envelope.usable || envelope.frozen || envelope.owed);
  write('envelopes', shown.map(({ title, usable, frozen, owed, taken }) => {
    const left = usable + frozen;
    const [kind, amount] = owed ? ['spent', `갚을 돈 ${won(owed)}`] : frozen ? ['frozen', `묶임 ${won(left)}`] : left ? ['', won(left)] : ['taken', `되찾아 감 ${won(taken)}`];
    return `<tr class="${kind}"><td>${safe(title ?? '원래 있던 돈')}</td><td>${amount}</td></tr>`;
  }).join(''));
  const debt = wallet.envelopes.find(envelope => envelope.owed > 0);
  $('repay').hidden = !debt || wallet.usable === 0;
  if (debt) {
    const amount = Math.min(debt.owed, wallet.usable);
    write('repay', `${won(amount)} 갚기`);
    $('repay').onclick = async () => {
      await minji('갚았습니다', `/wallets/${MINJI}/repayments`, { payout: debt.payout, amount });
      stay($('repay'));
    };
  }
  $('undo').disabled = !state.paid;
}

/** 답을 듣지 못한 요청의 번호. 같은 버튼을 다시 누르면 같은 번호로 보내서, 이미 처리된 결제가 또 빠지지 않게 한다. */
const unanswered = new Map();

async function minji(done, path, body) {
  const what = path + JSON.stringify(body);
  const key = unanswered.get(what) ?? crypto.randomUUID();
  unanswered.set(what, key);
  try {
    await api('POST', path, body, { 'Idempotency-Key': key });
    unanswered.delete(what);
    $('answer').textContent = `${done}.`;
    return key;
  } catch (error) {
    $('answer').textContent = `${error.message}.`;
    return null;
  } finally {
    await refresh().catch(() => {});
  }
}

/** 누른 버튼이 꺼지거나 사라지면 초점을 결제 버튼에 둔다. 그냥 두면 다음 Tab이 맨 위의 큰 버튼으로 간다. */
function stay(button) {
  const lost = [button, document.body].includes(document.activeElement);
  if (lost && (button.disabled || button.hidden)) document.querySelector('[data-pay]').focus();
}

for (const button of document.querySelectorAll('[data-pay]')) {
  const amount = Number(button.dataset.pay);
  button.addEventListener('click', async () => {
    state.paid = await minji(`${won(amount)}을 결제했습니다`, `/wallets/${MINJI}/payments`, { amount }) ?? state.paid;
    $('undo').disabled = !state.paid;
  });
}
$('undo').addEventListener('click', async () => {
  const paid = state.paid;
  if (await minji('취소했습니다. 돈은 꺼냈던 곳으로 돌아갑니다', `/payments/${paid}/cancel`) && state.paid === paid) state.paid = null;
  $('undo').disabled = !state.paid;
  stay($('undo'));
});

// ---- 다른 손님들과 기록

const deeds = []; // 보이는 줄
let nextDeed = 0; // 다음 줄을 끼울 때
const VERBS = { PAY: '결제', SEND: '송금', CANCEL: '취소' };

/**
 * 읽을 때마다 새 일이 여럿 와 있다. 한꺼번에 바꾸면 읽을 수 없어서 1초에 하나씩, 가장 새것만 맨 위에 끼운다.
 * 맨 위의 것보다 먼저 한 일은 끼우지 않는다. 끼우면 손님들이 쉬는 동안 옛 일이 새 일처럼 자꾸 올라온다.
 */
function drawDeeds(recent) {
  if (Date.now() < nextDeed) return;
  const newer = recent.filter(({ at }) => !deeds.length || at > deeds[0].at).sort((a, b) => b.at.localeCompare(a.at));
  if (!newer.length) return;
  nextDeed = Date.now() + 1_000;
  deeds.unshift(...newer.slice(0, deeds.length ? 1 : ROWS));
  deeds.splice(ROWS);
  write('deeds', deeds.map(({ wallet, to, kind, amount, refused }) =>
    `<tr><td>${wallet}번</td><td>${to ? `${to}번에게 ` : ''}${won(amount)} ${VERBS[kind]}${refused ? ` 거절: ${safe(refused)}` : ''}</td></tr>`).join(''));
}

function drawEvents(view) {
  write('events', (view?.events ?? []).slice(-ROWS).toReversed().map(({ at, by, what }) =>
    `<tr><td>${clock(at)}</td><td>${safe(by)}</td><td>${safe(what)}</td></tr>`).join(''));
}

// ---- 되풀이해 읽기

// 답은 물은 차례대로 오지 않는다. 늦게 온 옛 답을 그리면 화면이 앞 단계로 돌아간다.
let asked = 0, drawn = 0;

async function refresh(again = false) {
  const turn = ++asked;
  await follow();
  const { id } = state;
  // 지급을 먼저 읽는다. 한꺼번에 물으면 그림을 더 먼저 읽을 때가 있어서, 다 끝났다는 제목 아래에 덜 끝난 그림이 붙는다.
  const view = id && await api('GET', payout(''));
  const [all, wallet] = await Promise.all([id && api('GET', `/demo/people/${id}`), api('GET', `/wallets/${MINJI}`)]);
  // 지급을 읽고 나서 그림을 읽기 전에 다 끝났으면 모두 한 번 더 읽는다. 그대로 그리면 다 끝난 그림 위에 되찾고 있다는 제목이 0.5초쯤 남는다.
  if (!again && view?.unsettled && !all.includes('3') && !right.some(person => all[person] === '0')) return refresh(true);
  const uploaded = view?.rosters.at(-1);
  // 화면을 새로 열었거나, 풀었다가 다시 멈춰서 그사이 돈이 더 나갔거나, 취소한 돈이 돌아왔으면 올려 둔 명단을 다시 살펴본다.
  const checking = uploaded && !uploaded.appliedAt && view.holds.length > 0 && `${view.id}/${uploaded.no}/${view.holds.at(-1)?.id}/${view.gone}`;
  if (checking && state.checkedAt !== checking) {
    const justNow = state.checkedAt === null && state.checked?.no === uploaded.no;
    if (!justNow) state.checked = await api('GET', payout(`/rosters/${uploaded.no}`));
    state.checkedAt = checking;
  }
  if (turn < drawn || state.id !== id) return;
  drawn = turn;
  Object.assign(state, { view: view || null, people: all || null });
  // 처음 10명도 그렇다. 이미 줬으면 누구에게 줬는지만 다시 알려 준다.
  if (!state.ten && stage() === 'ten') state.ten = await api('POST', payout('/sample'));
  drawCrowd();
  drawDesk();
  drawWallet(wallet);
  drawEvents(view);
}

/** 서버를 다시 켜는 중일 수 있다. 버튼은 그대로 둔다. */
function unread() {
  const title = '서버에서 읽어 오지 못했습니다';
  tell(title, '다시 묻고 있습니다. 보이는 숫자는 마지막에 읽은 것입니다.');
  news('down', title);
}

async function poll() {
  try {
    await Promise.all([refresh(), api('GET', '/demo/deeds').then(drawDeeds)]);
  } catch {
    unread();
  }
  setTimeout(poll, POLL_MS);
}

poll();

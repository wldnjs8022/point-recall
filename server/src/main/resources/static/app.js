// 화면은 규칙을 모른다. 0.5초마다 지급과 지갑을 읽어 그리고, 버튼은 API를 부르기만 한다.

const POLL_MS = 500;
const MINJI = 7;
const PEOPLE = 100_000;
const EACH = 10_000;
const PLAN = { title: '첫 구매 고객 1만 원', people: PEOPLE, total: PEOPLE * EACH, each: EACH, perSecond: 4_000, by: '담당자' };
const STOPPER = '당직'; // 멈춤을 누르는 사람
const ROWS = 8; // 아래 두 목록에 보이는 줄

// 열에 셋만 처음 산 사람이다. 처음에 올리는 명단은 그 조건을 빠뜨려서 모두에게 준다. 계획도 같은 조건으로 적어서 견줘도 똑같다.
const isFirst = wallet => wallet % 10 < 3;
const roster = amount => Array.from({ length: PEOPLE }, (_, i) => `${i + 1},${amount(i + 1)}`).join('\n');
const WRONG = () => roster(() => EACH);
const FIXED = () => roster(wallet => (isFirst(wallet) ? EACH : 0));

const $ = id => document.getElementById(id);
const won = n => `${n.toLocaleString('ko-KR')}원`;
const people = n => `${n.toLocaleString('ko-KR')}명`;
/** 사람이 적은 글을 HTML에 넣을 때 쓴다. */
const safe = text => String(text).replace(/[&<>"']/g, c => `&#${c.charCodeAt()};`);

/** 큰 금액은 만 원까지만 읽는다. 6억 9,543만 원 */
function man(n) {
  if (n < 10_000) return won(n);
  const [eok, rest] = [Math.floor(n / 1e8), Math.floor((n % 1e8) / 1e4)];
  return [eok && `${eok.toLocaleString('ko-KR')}억`, rest && `${rest.toLocaleString('ko-KR')}만`].filter(Boolean).join(' ') + ' 원';
}

const state = {
  id: null,
  over: 0, // '처음부터 다시'로 끝낸 지급
  view: null,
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
  const answer = response.headers.get('Content-Type')?.includes('json') ? JSON.parse(text) : null;
  if (!response.ok) throw new Error(answer?.problems?.map(p => p.message).join('. ') ?? answer?.message ?? `서버가 ${response.status}로 답했습니다`);
  return answer;
}

// ---- 지급을 맡은 사람

/** 지금 어디까지 왔나. 지급의 모습만 보고 정하므로 화면을 새로 열어도 이어서 할 수 있다. */
function stage() {
  const { view } = state;
  if (!view) return 'plan';
  const applied = view.rosters.filter(roster => roster.appliedAt).length;
  const waiting = view.rosters.length > 0 && !view.rosters.at(-1).appliedAt;
  if (applied === 0) return waiting ? 'uploaded' : 'plan';
  if (stops().length > 0) return waiting ? 'fixed' : 'stopped';
  if (view.received === 0) return 'approved';
  if (view.holds.length > 0) return 'ten';
  if (applied === 1) return view.received < view.people ? 'giving' : 'given';
  return view.unsettled > 0 ? 'taking' : 'settled';
}

/** 사람이나 대사가 건 멈춤. 지급이 달고 태어난 '시작 전'은 뺀다. 그것은 '나머지도 주기'로만 푼다. */
const stops = () => state.view.holds.filter(hold => !hold.birth);
const ids = holds => holds.map(hold => hold.id);
const payout = path => `/payouts/${state.id}${path}`;
const lastRoster = () => state.view.rosters.at(-1).no;

/** 가장 늦게 만든 지급을 이어서 본다. 화면을 새로 열었거나, 다른 화면에서 먼저 시작했을 때 그렇다. */
async function follow() {
  if (state.id !== null) return;
  const last = Math.max(0, ...Object.keys(await api('GET', '/payouts')).map(Number));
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
  stop: () => api('POST', payout('/holds'), { reason: '처음 산 사람이 아닌데 받았다', by: STOPPER }),
  release: () => api('POST', payout('/release'), { by: '승인자', holds: ids(stops()) }),
  fix: () => look(FIXED()),
  apply: () => api('POST', payout(`/rosters/${lastRoster()}/apply`), { by: '승인자', holds: ids(stops()) }),
  async check() { state.proof = await api('GET', '/check'); },
  async again() { Object.assign(state, { id: null, over: state.id, view: null, ten: null, checked: null, proof: null }); },
};

/** 단계마다 차례 표시의 위치, 하는 말, 누를 것 */
const stages = {
  plan: {
    step: 0, go: ['명단 올리기', 'upload'],
    say: () => `<p>계획은 <strong>10만 명에게 1만 원씩, 모두 10억 원</strong>입니다.</p><p><small>명단을 올리면 계획과 견줍니다.</small></p>`,
  },
  uploaded: {
    step: 0, go: ['승인하기', 'approve'],
    say: () => state.checked.problems.map(problem => `<p class="bad">${safe(problem.message)}</p>`).join('')
      || `<p>명단이 계획과 <strong>똑같습니다</strong>.</p><p><small>둘 다 '처음 산 사람만'이라는 조건을 빠뜨렸습니다. 아무도 모릅니다.</small></p>`,
  },
  approved: {
    step: 1, go: ['처음 10명에게 주기', 'ten'],
    say: () => `<p>먼저 <strong>10명에게만</strong> 주고 멈춰 섭니다.</p>`,
  },
  ten: {
    step: 1, go: ['나머지도 주기', 'start'],
    say: () => `<p>10명이 받았습니다. 아직은 쓸 수 없습니다.</p>` + (state.ten?.length
      ? `<div class="ten">${state.ten.map(line => `<span>${line.wallet}번 ${won(line.amount)}</span>`).join('')}</div>` : ''),
  },
  giving: {
    step: 2, go: ['멈춤', 'stop'],
    say: view => `<p><strong>${people(view.received)}</strong>이 받았습니다.</p><p><small>받은 사람 열에 일곱은 받으면 안 됩니다.</small></p>`,
  },
  given: {
    step: 2, go: ['멈춤', 'stop'],
    say: view => `<p>${people(view.received)}이 모두 받았습니다.</p><p><small>받은 사람 열에 일곱은 받으면 안 됩니다.</small></p>`,
  },
  stopped: {
    step: 3, go: ['고친 명단 올리기', 'fix'], other: ['그냥 풀기', 'release'],
    say: () => (stoppedIn() === null
      ? `<p><strong>더 나가지 않게 막았습니다.</strong></p><p><small>누르기 전에 시작한 결제가 끝나기를 기다립니다.</small></p>`
      : `<p><strong>${stoppedIn()}초 만에 멈췄습니다.</strong> 더 나가지 않고, 나간 돈도 못 씁니다.</p>
        <p><small>누가 잘못 받았는지는 이제부터 천천히 찾으면 됩니다.</small></p>`) + whoStopped(),
  },
  fixed: {
    step: 3, go: ['적용하기', 'apply'], other: ['그냥 풀기', 'release'],
    say: () => previewOf(state.checked.preview) + whoStopped(),
  },
  taking: {
    step: 4,
    say: view => `<p>되찾고, 못 준 사람에게는 마저 줍니다. <strong>${people(view.unsettled)}</strong> 남았습니다.</p>
      <p><small>맞게 받은 사람은 벌써 풀렸습니다.</small></p>`,
  },
  settled: {
    step: 4, go: ['검산하기', 'check'],
    say: view => `<p>되찾을 수 있는 돈은 다 되찾았습니다.</p>
      <p><small>${people(view.owing)}은 이미 써 버려서 갚을 돈이 남았습니다. <a href="/api${payout('/owing')}" download="owing.csv">명단</a></small></p>`,
  },
  proved: {
    step: 5, go: ['처음부터 다시', 'again'],
    say: () => `<p>멈췄다고 답한 뒤에 나가거나 쓰인 돈 <strong>${won(state.proof.leaked)}</strong></p>
      <p>원장이나 명단과 맞지 않는 봉투 <strong>${state.proof.mismatched.toLocaleString('ko-KR')}개</strong></p>`,
  },
};

/** 멈춤을 걸고 나서 "멈췄다"고 답하기까지 걸린 초. 하던 일이 아직 끝나지 않았으면 null이다. */
function stoppedIn() {
  const { placedAt, quietAt } = stops()[0];
  return quietAt ? ((new Date(quietAt) - new Date(placedAt)) / 1000).toFixed(3) : null;
}

/** 이 화면에서 누른 것 말고 또 걸려 있으면 누가 왜 걸었는지 모두 보여 준다. '적용하기'와 '그냥 풀기'가 그것까지 함께 풀기 때문이다. */
const whoStopped = () => stops().some(hold => hold.placedBy !== STOPPER)
  ? stops().map(({ placedBy, reason }) => `<p><b>${safe(placedBy)}</b> ${safe(reason)}</p>`).join('') : '';

const previewOf = ({ takeBack, give, refund, owing }) => `
  <p><strong>${people(takeBack.people)}</strong>에게서 <strong>${man(takeBack.amount)}</strong>을 되찾습니다.</p>
  <p>이미 쓴 ${people(owing.people)}에게는 갚을 돈 ${man(owing.amount)}이 남습니다.</p>
  ${refund.people ? `<p>이미 갚은 ${people(refund.people)}에게는 ${man(refund.amount)}을 돌려줍니다.</p>` : ''}
  <p><small>${give.people ? `덜 받은 ${people(give.people)}에게는 마저 주고, ` : ''}나머지는 멈춤만 풀립니다.</small></p>`;

/** 막대. 고친 명단을 적용하기 전에는 준 돈이 어디에 있는지, 적용한 뒤에는 잘못 준 돈이 어떻게 됐는지를 보여 준다. */
function barOf(view, now) {
  if (!view || view.given === 0) return [];
  if (['taking', 'settled', 'proved'].includes(now)) {
    const rest = view.wrong - view.taken - view.repaid - view.owed;
    return [['taken', '되찾은 돈', view.taken], ['repaid', '갚은 돈', view.repaid], ['gone', '못 되찾은 돈', view.owed], ['rest', '되찾는 중', rest]]
      .filter(([, , amount]) => amount > 0);
  }
  const frozen = view.holds.length > 0;
  const parts = [['gone', '이미 쓴 돈', view.gone], [frozen ? 'kept frozen' : 'kept', frozen ? '아직 안 써서 묶인 돈' : '아직 안 쓴 돈', view.given - view.gone - view.taken]];
  // 한 번 고친 뒤에 또 멈췄으면 되찾은 돈이 있고, 계획에 적힌 합계는 이제 줄 돈이 아니다.
  return view.taken > 0 ? [...parts, ['taken', '되찾은 돈', view.taken]] : [...parts, ['rest', '아직 안 준 돈', Math.max(view.plan.total - view.given, 0)]];
}

function drawDesk() {
  const { view } = state;
  let now = stage();
  if (now === 'settled' && state.proof) now = 'proved';
  const { step, say, go, other } = stages[now];

  [...$('steps').children].forEach((item, i) => {
    item.className = i < step ? 'past' : i === step ? `now${['stopped', 'fixed'].includes(now) ? ' stopped' : ''}` : '';
  });
  $('event').textContent = view?.received ? `${people(view.received)}에게 ${man(view.given)}을 줬습니다` : '';

  const proved = now === 'proved';
  const recovered = ['taking', 'settled'].includes(now);
  $('big-label').textContent = proved ? `가진 돈에서 갚을 돈을 빼면 처음부터 맞게 준 것과 다른 사람 (${people(state.proof.people)} 가운데)`
    : recovered ? '되찾은 돈' : '받은 사람들이 이미 쓴 돈';
  $('number').textContent = (proved ? state.proof.different : recovered ? view.taken : view?.gone ?? 0).toLocaleString('ko-KR');
  $('unit').textContent = proved ? '명' : '원';
  $('big').classList.toggle('calm', proved || recovered || !view?.gone);

  const parts = barOf(view, now);
  $('bar').ariaLabel = parts.map(([, name, amount]) => `${name} ${man(amount)}`).join(', ');
  $('bar').replaceChildren(...parts.map(([kind, , amount]) => element('i', { className: kind, style: `flex-grow:${amount}` })));
  $('legend').innerHTML = parts.map(([kind, name, amount]) => `<li><i class="${kind}"></i>${name} <b>${man(amount)}</b></li>`).join('');

  $('say').innerHTML = say(view) + (state.error ? `<p class="bad">${safe(state.error)}</p>` : '');
  label($('go'), go);
  $('go').classList.toggle('stop', go?.[1] === 'stop');
  label($('other'), other);
}

function label(button, action) {
  button.hidden = !action;
  // 하는 일이나 풀 멈춤이 바뀌면 1초 동안 눌리지 않게 한다. 급해서 두 번 누르면 두 번째는 방금 바뀐 버튼을 누르게 된다.
  const what = action ? `${action[1]} ${ids(state.view?.holds ?? [])}` : '';
  if (button.dataset.what !== what) Object.assign(button.dataset, { what, since: Date.now() });
  wake(button);
  [button.textContent, button.dataset.does] = action ?? ['', ''];
}

const wake = button => { button.disabled = state.busy || Date.now() - button.dataset.since < 1_000; };

// 화면을 다시 그릴 때만 켜면, 버튼이 바뀌자마자 서버를 읽지 못하게 됐을 때 꺼진 채로 남는다. 읽지는 못해도 멈출 수는 있을지 모른다.
setInterval(() => [$('go'), $('other')].forEach(wake), 200);

// 그 1초 동안 또 누르면 그때부터 다시 센다. 멈춤을 마구 눌러도 다음 단계까지 가지 않는다.
addEventListener('pointerdown', ({ target }) => {
  if (target.disabled && target.dataset.does !== 'stop') target.dataset.since = Date.now();
}, true);

for (const button of [$('go'), $('other')]) {
  button.addEventListener('click', async () => {
    Object.assign(state, { busy: true, error: '' });
    drawDesk();
    try {
      await does[button.dataset.does]();
      await refresh();
    } catch (error) {
      state.error = error.message;
    }
    state.busy = false;
    drawDesk();
    // 누른 버튼이 꺼지면 초점이 사라진다. 자판으로 누르는 사람이 다음 Tab으로 '그냥 풀기'에 닿지 않고 할 말부터 읽게 한다.
    if (document.activeElement === document.body) $('say').focus();
  });
}

// ---- 민지

function drawWallet(wallet) {
  $('usable').innerHTML = `쓸 수 있는 돈 <b>${won(wallet.usable)}</b>`;
  // 예전 지급은 돈이나 갚을 돈이 남은 것만 보여 준다.
  const shown = wallet.envelopes.filter((envelope, i) => i === 0 || envelope.usable || envelope.frozen || envelope.owed);
  $('envelopes').innerHTML = shown.map(({ payout: from, title, usable, frozen, owed, taken }) => {
    const left = usable + frozen;
    const kind = from === undefined ? 'own' : frozen > 0 ? 'frozen' : left === 0 ? 'empty' : '';
    return `<div class="envelope ${kind}"><span class="from">${safe(title ?? '제 돈')}</span>${kind === 'frozen' ? '<span class="stamp">확인 중</span>' : ''}
      ${owed ? `<span class="owed">갚을 돈 ${won(owed)}</span>` : left === 0 ? `<span class="from">${won(taken)}을 되찾아 갔습니다</span>` : `<b>${won(left)}</b>`}</div>`;
  }).join('');
  const debt = wallet.envelopes.find(envelope => envelope.owed > 0);
  $('repay').hidden = !debt || wallet.usable === 0;
  if (debt) {
    const amount = Math.min(debt.owed, wallet.usable);
    $('repay').textContent = `${won(amount)} 갚기`;
    $('repay').onclick = () => minji('갚았습니다', `/wallets/${MINJI}/repayments`, { payout: debt.payout, amount });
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
    $('answer').className = 'answer';
    $('answer').textContent = done;
    return key;
  } catch (error) {
    $('answer').className = 'answer refused';
    $('answer').textContent = error.message;
    return null;
  } finally {
    await refresh().catch(() => {});
  }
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
  if (await minji('취소했습니다. 돈은 꺼냈던 봉투로 돌아갑니다', `/payments/${paid}/cancel`) && state.paid === paid) state.paid = null;
  $('undo').disabled = !state.paid;
});

// ---- 다른 손님들과 기록

const deeds = new Map(); // 두 서버가 저마다 제 손님이 한 일만 알려 주므로 여기서 합친다.
const VERBS = { PAY: '결제', SEND: '송금', CANCEL: '취소' };

function drawDeeds(fresh) {
  for (const deed of fresh) deeds.set(deed.key, deed);
  const newest = [...deeds.values()].sort((a, b) => b.at.localeCompare(a.at));
  for (const old of newest.splice(60)) deeds.delete(old.key);
  $('deeds').innerHTML = newest.slice(0, ROWS).map(({ wallet, to, kind, amount, refused }) =>
    `<li><span class="n">${wallet}번</span><span>${to ? `${to}번에게 ` : ''}${won(amount)} ${VERBS[kind]}</span>${refused ? `<span class="why">거절: ${safe(refused)}</span>` : ''}</li>`).join('');
}

function drawEvents(view) {
  $('events').innerHTML = (view?.events ?? []).slice(-ROWS).toReversed().map(({ at, by, what }) =>
    `<li><time>${new Date(at).toTimeString().slice(0, 8)}</time><span class="by">${safe(by)}</span><span class="what">${safe(what)}</span></li>`).join('');
}

function element(tag, props) {
  const made = document.createElement(tag);
  for (const [name, value] of Object.entries(props)) name === 'style' ? made.setAttribute(name, value) : made[name] = value;
  return made;
}

// ---- 되풀이해 읽기

async function refresh() {
  await follow();
  const [view, wallet] = await Promise.all([state.id && api('GET', payout('')), api('GET', `/wallets/${MINJI}`)]);
  const uploaded = view?.rosters.at(-1);
  // 화면을 새로 열었거나, 풀었다가 다시 멈춰서 그사이 돈이 더 나갔거나, 취소한 돈이 돌아왔으면 올려 둔 명단을 다시 살펴본다.
  const checking = uploaded && !uploaded.appliedAt && view.holds.length > 0 && `${view.id}/${uploaded.no}/${view.holds.at(-1)?.id}/${view.gone}`;
  if (checking && state.checkedAt !== checking) {
    const justNow = state.checkedAt === null && state.checked?.no === uploaded.no;
    if (!justNow) state.checked = await api('GET', payout(`/rosters/${uploaded.no}`));
    state.checkedAt = checking;
  }
  state.view = view || null;
  // 처음 10명도 그렇다. 이미 줬으면 누구에게 줬는지만 다시 알려 준다.
  if (!state.ten && stage() === 'ten') state.ten = await api('POST', payout('/sample'));
  drawDesk();
  drawWallet(wallet);
  drawEvents(view);
}

async function poll() {
  try {
    await Promise.all([refresh(), api('GET', '/demo/deeds').then(drawDeeds)]);
  } catch {
    // 서버를 다시 켜는 중일 수 있다. 버튼은 그대로 둔다.
    $('say').innerHTML = `<p class="bad">서버에서 읽어 오지 못했습니다. 다시 묻고 있습니다.</p><p><small>보이는 숫자는 마지막에 읽은 것입니다.</small></p>`;
  }
  setTimeout(poll, POLL_MS);
}

poll();

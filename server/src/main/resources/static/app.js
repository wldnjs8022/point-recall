// 화면은 규칙을 모른다. 0.5초마다 지급과 지갑을 읽어 그리고, 버튼은 API를 부르기만 한다.

const POLL_MS = 500;
const MINJI = 7;
const PEOPLE = 100_000;
const EACH = 10_000;
const PLAN = { title: '첫 구매 고객 1만 원', people: PEOPLE, total: PEOPLE * EACH, each: EACH, perSecond: 4_000, by: '담당자' };
const ROWS = 8; // 아래 두 목록에 보이는 줄

// 열에 셋만 처음 산 사람이다. 처음에 올리는 명단은 그 조건을 빠뜨려서 모두에게 준다. 계획도 같은 조건으로 적어서 견줘도 똑같다.
const isFirst = wallet => wallet % 10 < 3;
const roster = amount => Array.from({ length: PEOPLE }, (_, i) => `${i + 1},${amount(i + 1)}`).join('\n');
const WRONG = () => roster(() => EACH);
const FIXED = () => roster(wallet => (isFirst(wallet) ? EACH : 0));

const $ = id => document.getElementById(id);
const won = n => `${n.toLocaleString('ko-KR')}원`;
const people = n => `${n.toLocaleString('ko-KR')}명`;
const newKey = () => crypto.randomUUID();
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
  view: null,
  ten: null, // 처음 10명
  checked: null, // 마지막에 올린 명단을 살펴본 것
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
  const answer = text ? JSON.parse(text) : null;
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
  if (applied === 1 && view.received === 0) return 'approved';
  if (view.holds.length === 0) return applied === 1 ? (view.received < view.people ? 'giving' : 'given') : view.unsettled > 0 ? 'taking' : 'settled';
  if (view.holds.length === 1 && view.holds[0].reason === '시작 전') return 'ten';
  return waiting ? 'fixed' : 'stopped';
}

const holdIds = () => state.view.holds.map(hold => hold.id);
const payout = path => `/payouts/${state.id}${path}`;
const lastRoster = () => state.view.rosters.at(-1).no;

const does = {
  async upload() {
    if (state.id === null || state.view.rosters.length > 0) state.id = (await api('POST', '/payouts', PLAN)).id;
    state.checked = await api('POST', payout('/rosters?by=%EB%8B%B4%EB%8B%B9%EC%9E%90'), WRONG());
  },
  approve: () => api('POST', payout(`/rosters/${lastRoster()}/apply`), { by: '승인자' }),
  async ten() { state.ten = await api('POST', payout('/sample')); },
  start: () => api('POST', payout('/release'), { by: '승인자', holds: holdIds() }),
  stop: () => api('POST', payout('/holds'), { reason: '처음 산 사람이 아닌데 받았다', by: '당직' }),
  release: () => api('POST', payout('/release'), { by: '승인자', holds: holdIds() }),
  async fix() { state.checked = await api('POST', payout('/rosters?by=%EB%8B%B4%EB%8B%B9%EC%9E%90'), FIXED()); },
  apply: () => api('POST', payout(`/rosters/${lastRoster()}/apply`), { by: '승인자', holds: holdIds() }),
  async check() { state.proof = await api('GET', '/check'); },
  async again() { Object.assign(state, { id: null, view: null, ten: null, checked: null, proof: null }); },
};

/** 단계마다 차례 표시의 위치, 하는 말, 누를 것 */
const stages = {
  plan: {
    step: 0, go: ['명단 올리기', 'upload'],
    say: () => `<p>계획은 <strong>10만 명에게 1만 원씩, 모두 10억 원</strong>입니다.</p><p><small>명단을 올리면 계획과 견줍니다.</small></p>`,
  },
  uploaded: {
    step: 0, go: ['승인하기', 'approve'],
    say: () => `<p>명단이 계획과 <strong>똑같습니다</strong>.</p><p><small>둘 다 '처음 산 사람만'이라는 조건을 빠뜨렸습니다. 아무도 모릅니다.</small></p>`,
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
    say: view => stoppedIn(view.holds) === null
      ? `<p><strong>더 나가지 않게 막았습니다.</strong></p><p><small>누르기 전에 시작한 결제가 끝나기를 기다립니다.</small></p>`
      : `<p><strong>${stoppedIn(view.holds)}초 만에 멈췄습니다.</strong> 그 뒤로 움직인 돈 <strong>${won(view.leaked)}</strong></p>
        <p><small>누가 잘못 받았는지는 이제부터 천천히 찾으면 됩니다.</small></p>`,
  },
  fixed: {
    step: 3, go: ['적용하기', 'apply'], other: ['그냥 풀기', 'release'],
    say: () => previewOf(state.checked.preview),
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
    say: () => `<p>멈췄다고 답한 뒤에 움직인 돈 <strong>${won(state.proof.leaked)}</strong></p>
      <p>원장이나 명단과 맞지 않는 봉투 <strong>${state.proof.mismatched.toLocaleString('ko-KR')}개</strong></p>`,
  },
};

/** 마지막 멈춤을 걸고 나서 "멈췄다"고 답하기까지 걸린 초. 하던 일이 아직 끝나지 않았으면 null이다. */
function stoppedIn(holds) {
  const { placedAt, quietAt } = holds.at(-1);
  return quietAt ? ((new Date(quietAt) - new Date(placedAt)) / 1000).toFixed(3) : null;
}

const previewOf = ({ takeBack, give, owing }) => `
  <p><strong>${people(takeBack.people)}</strong>에게서 <strong>${man(takeBack.amount)}</strong>을 되찾습니다.</p>
  <p>이미 쓴 ${people(owing.people)}에게는 갚을 돈 ${man(owing.amount)}이 생깁니다.</p>
  <p><small>${give.people ? `아직 못 받은 ${people(give.people)}에게는 마저 주고, ` : ''}나머지는 멈춤만 풀립니다.</small></p>`;

/** 막대. 고친 명단을 적용하기 전에는 준 돈이 어디에 있는지, 적용한 뒤에는 잘못 준 돈이 어떻게 됐는지를 보여 준다. */
function barOf(view, now) {
  if (!view || view.given === 0) return [];
  if (['taking', 'settled', 'proved'].includes(now)) {
    const rest = view.wrong - view.taken - view.repaid - view.owed;
    return [['taken', '되찾은 돈', view.taken], ['repaid', '갚은 돈', view.repaid], ['gone', '못 되찾은 돈', view.owed], ['rest', '되찾는 중', rest]]
      .filter(([, , amount]) => amount > 0);
  }
  const frozen = view.holds.length > 0;
  return [['gone', '이미 쓴 돈', view.gone], [frozen ? 'kept frozen' : 'kept', frozen ? '아직 안 써서 묶인 돈' : '아직 안 쓴 돈', view.given - view.gone],
    ['rest', '아직 안 준 돈', Math.max(view.plan.total - view.given, 0)]];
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
  $('big-label').textContent = proved ? `처음부터 맞게 줬을 때와 가진 돈이 다른 사람 (${people(state.proof.people)} 가운데)`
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
  button.disabled = state.busy;
  if (action) [button.textContent, button.dataset.does] = action;
}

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

async function minji(done, path, body) {
  const key = newKey();
  try {
    await api('POST', path, body, { 'Idempotency-Key': key });
    $('answer').className = 'answer';
    $('answer').textContent = done;
    return key;
  } catch (error) {
    $('answer').className = 'answer refused';
    $('answer').textContent = error.message;
    return null;
  } finally {
    await refresh();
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
  state.paid = null;
  await minji('취소했습니다. 돈은 꺼냈던 봉투로 돌아갑니다', `/payments/${paid}/cancel`);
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
  const [view, wallet] = await Promise.all([state.id && api('GET', payout('')), api('GET', `/wallets/${MINJI}`)]);
  const uploaded = view?.rosters.at(-1);
  // 화면을 새로 열었으면 올려 둔 명단을 다시 살펴본다.
  if (uploaded && !uploaded.appliedAt && state.checked?.no !== uploaded.no) state.checked = await api('GET', payout(`/rosters/${uploaded.no}`));
  state.view = view || null;
  drawDesk();
  drawWallet(wallet);
  drawEvents(view);
}

async function poll() {
  try {
    await Promise.all([refresh(), api('GET', '/demo/deeds').then(drawDeeds)]);
  } catch {
    // 서버를 다시 켜는 중일 수 있다. 다음에 다시 읽는다.
  }
  setTimeout(poll, POLL_MS);
}

// 새로 열면 마지막에 만든 지급부터 이어서 본다.
api('GET', '/payouts').then(titles => { state.id = Object.keys(titles).map(Number).sort((a, b) => b - a)[0] ?? null; }).catch(() => {}).finally(poll);

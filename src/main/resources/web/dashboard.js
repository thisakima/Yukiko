'use strict';

const $ = id => document.getElementById(id);
const panels = [...document.querySelectorAll('[data-panel]')];
const pages = { '/': 'home', '/dashboard': 'dashboard', '/thoughts': 'thoughts',
  '/relationships': 'relationships', '/stats': 'stats', '/logs': 'logs' };
const titles = { home: 'Обзор', dashboard: 'Состояние', thoughts: 'Память',
  relationships: 'Люди', stats: 'Активность', logs: 'Журнал' };
const phases = { initializing: 'Инициализация', thinking: 'Обдумывает следующий шаг', acting: 'Выполняет действие',
  waiting: 'Ждёт следующего события', offline: 'Ожидает подключения', error: 'Сбой в работе', stopped: 'Остановлена' };
let zone, clockOffset = 0;
let dateTime = new Intl.DateTimeFormat('ru-RU', { dateStyle: 'short', timeStyle: 'short' });
const shortDate = new Intl.DateTimeFormat('ru-RU', { day: '2-digit', month: '2-digit', timeZone: 'UTC' });
let revision = 0, page = '', timer, pending, events = [], logsAvailable = false;
let avatarUrl, avatarTag, avatarRefreshedAt = -Infinity;

function el(tag, text, className) {
  const node = document.createElement(tag);
  if (text != null) node.textContent = text;
  if (className) node.className = className;
  return node;
}

function empty(container, text) { container.replaceChildren(el('p', text, 'empty')); }

async function api(path, signal) {
  const response = await fetch(path, { signal });
  if (!response.ok) throw new Error(`HTTP ${response.status}`);
  return response.json();
}

function status(data) {
  if (Number.isFinite(data.now)) clockOffset = data.now - Date.now();
  if (data.zone && data.zone !== zone) {
    // Fixed Java ZoneOffsets may not be valid IANA names in older browsers.
    try { dateTime = new Intl.DateTimeFormat('ru-RU', { dateStyle: 'short', timeStyle: 'short', timeZone: data.zone }); }
    catch (error) { if (!(error instanceof RangeError)) throw error; }
    zone = data.zone;
  }
  updateClock();
  const name = data.name || 'Yukiko';
  $('profile-name').textContent = name;
  $('brand-name').textContent = name;
  $('top-name').textContent = name;
  $('portrait-initial').textContent = [...name][0] || '✦';
  document.title = `${name} · ${titles[page]}`;
  const transport = !data.processAlive ? 'Остановлено' : data.telegramReady ? 'На связи' :
    data.telegramOnline ? 'Синхронизация' : 'Нет связи';
  $('connection').textContent = `Telegram · ${transport}`;
  $('connection-dot').classList.toggle('ready', data.telegramReady);
  $('home-transport').textContent = transport;
  $('home-queue').textContent = data.queued;
}

function formatTime(minute) {
  return `${String(Math.floor(minute / 60)).padStart(2, '0')}:${String(minute % 60).padStart(2, '0')}`;
}

function phase(data) { return data.resting ? 'Отдыхает' : phases[data.phase] || 'Нет данных'; }

function renderHome(mood, queue) {
  $('hero-phase').textContent = phase(mood);
  $('hero-context').textContent = mood.locationSource && mood.activity ? `${mood.locationSource} · ${mood.activity}` : '';
  $('home-sent').textContent = mood.lastSentAt ? dateTime.format(mood.lastSentAt) : 'Нет данных';
  const host = $('home-events');
  if (!queue.items.length) return empty(host, 'Очередь пуста.');
  const list = el('ul', null, 'events');
  queue.items.forEach(item => list.append(el('li', item.text || 'Событие без текста')));
  host.replaceChildren(list);
}

async function refreshAvatar(signal, force) {
  if (!force && performance.now() - avatarRefreshedAt < 20_000) return;
  avatarRefreshedAt = performance.now();
  const img = $('avatar');
  try {
    const response = await fetch('/api/my-photo', { signal, cache: 'no-cache' });
    if (response.status === 404) {
      if (avatarUrl) URL.revokeObjectURL(avatarUrl);
      avatarUrl = avatarTag = undefined;
      img.removeAttribute('src');
      img.hidden = true;
      $('avatar-caption').textContent = 'Нет аватарки';
      return;
    }
    if (!response.ok) throw new Error(`HTTP ${response.status}`);
    const tag = response.headers.get('ETag');
    if (avatarUrl && tag && tag === avatarTag) {
      $('avatar-caption').textContent = 'Аватарка Telegram';
      return;
    }
    const blob = await response.blob();
    if (signal.aborted) return;
    if (avatarUrl) URL.revokeObjectURL(avatarUrl);
    avatarUrl = URL.createObjectURL(blob);
    avatarTag = tag;
    img.src = avatarUrl;
    img.hidden = false;
    $('avatar-caption').textContent = 'Аватарка Telegram';
  } catch (error) {
    if (error.name !== 'AbortError') $('avatar-caption').textContent = avatarUrl ? 'Последняя загруженная' : 'Аватарка недоступна';
  }
}

function meter(label, value) {
  const row = el('div', null, 'meter'), head = el('div');
  const bar = el('progress');
  bar.max = 100;
  bar.value = value;
  bar.setAttribute('aria-label', label);
  head.append(el('span', label), el('output', `${value}%`));
  row.append(head, bar);
  return row;
}

function renderState(data, transport) {
  const host = $('meters');
  const meters = [];
  if (data.energy != null) meters.push(meter('Энергия', data.energy));
  if (data.feeling) meters.push(meter(data.feeling.label, data.feeling.intensity));
  if (meters.length) host.replaceChildren(...meters);
  else empty(host, 'Состояние ещё не получено.');
  $('feeling-reason').textContent = data.feeling?.why || (data.energy != null && !data.feeling ? 'Нет активного эмоционального следа.' : '');

  const facts = $('context');
  facts.replaceChildren();
  for (const [label, value, source] of [
    ['Статус', phase(data)], ['Локация', data.location || 'Неизвестна', data.locationSource],
    ['Занятие', data.activity || 'Не задано', data.locationSource], ['Модель', transport.model || 'Не подключена']
  ]) {
    const desc = el('dd', value);
    if (source) desc.append(el('small', source));
    facts.append(el('dt', label), desc);
  }
}

function renderSchedule(data) {
  const host = $('schedule');
  $('schedule-date').textContent = `${new Intl.DateTimeFormat('ru-RU', { weekday: 'long', day: 'numeric', month: 'long', timeZone: 'UTC' }).format(new Date(data.date))} · ${data.zone}`;
  $('schedule-note').hidden = !data.schedule.length;
  if (!data.schedule.length) return empty(host, 'Распорядок не подключён.');
  const track = el('div', null, 'timeline');
  track.setAttribute('aria-hidden', 'true');
  const hours = el('div', null, 'timeline-hours');
  for (const hour of ['00:00', '06:00', '12:00', '18:00', '24:00']) hours.append(el('span', hour));
  const list = el('ol', null, 'schedule-list');
  for (const block of data.schedule) {
    const tile = el('span', null, `timeline-block ${block.kind}`);
    tile.style.flexBasis = `${(block.endMinute - block.startMinute) / 14.4}%`;
    track.append(tile);
    const item = el('li', null, block.current ? 'current' : '');
    const times = `${formatTime(block.startMinute)}–${formatTime(block.endMinute)}`;
    item.append(el('time', times), el('span', block.label));
    if (block.current) item.append(el('span', 'Активный слот', 'tag'));
    list.append(item);
  }
  const cursor = el('span', null, 'timeline-cursor');
  cursor.style.left = `${data.minute / 14.4}%`;
  track.append(cursor);
  host.replaceChildren(track, hours, list);
}

function renderMemory(memory, entries) {
  if (memory.content) $('working-memory').textContent = memory.content;
  else empty($('working-memory'), 'В рабочей памяти пока нет записей.');
  const host = $('diary');
  if (!entries.length) return empty(host, 'В дневнике пока нет записей.');
  const open = new Set([...host.querySelectorAll('details[open]')].map(d => d.dataset.id));
  host.replaceChildren(...entries.map(entry => {
    const item = el('details', null, 'entry');
    item.dataset.id = entry.id;
    item.open = open.has(entry.id);
    const title = entry.body.split('\n').find(line => line.trim()) || 'Запись';
    item.append(el('summary', `${entry.at ? `${dateTime.format(entry.at)} · ` : ''}${title.slice(0, 100)}`), el('p', entry.body));
    return item;
  }));
}

function renderPeople(people) {
  const host = $('people');
  if (!people.length) return empty(host, 'Заметок о людях пока нет.');
  const open = new Set([...host.querySelectorAll('details[open]')].map(d => d.dataset.id));
  host.replaceChildren(...people.map(person => {
    const card = el('details', null, 'card person'), summary = el('summary');
    card.dataset.id = person.userId;
    card.open = open.has(person.userId);
    const name = person.name || `ID ${person.userId}`;
    const picture = el('span', [...name][0], 'person-avatar');
    const img = el('img'); img.alt = ''; img.loading = 'lazy';
    img.addEventListener('error', () => img.remove(), { once: true });
    img.src = `/api/user-photo/${encodeURIComponent(person.userId)}`;
    picture.append(img);
    const intro = el('span');
    intro.append(el('strong', name), el('small', `Близость по памяти: ${person.intimacy}/100`));
    summary.append(picture, intro);
    card.append(summary);
    if (person.lastInteraction) card.append(el('small', `Последний контакт: ${dateTime.format(person.lastInteraction)}`));
    if (person.coldUntil > Date.now()) card.append(el('small', `Холодное отношение до ${dateTime.format(person.coldUntil)}`));
    if (person.notes.length) {
      const notes = el('ul');
      person.notes.forEach(note => notes.append(el('li', note)));
      card.append(notes);
    } else card.append(el('p', 'Нет отдельных заметок.', 'empty'));
    return card;
  }));
}

function renderActivity(data) {
  const host = $('activity');
  const labels = ['Владельцу', 'В группах', 'В других чатах'];
  const sum = items => items.reduce((a, b) => a + b, 0);
  const totals = data.days.map(d => sum(d.replies));
  const max = Math.max(1, ...totals);
  $('activity-total').textContent = `Всего: ${sum(totals)}`;
  if (!sum(totals)) return empty(host, 'С начала запуска ещё нет зарегистрированных ответов.');
  const legend = el('div', null, 'legend');
  labels.forEach(label => legend.append(el('span', label)));
  const rows = data.days.map((day, i) => {
    const row = el('div', null, 'activity-row'), track = el('div', null, 'activity-track');
    const breakdown = labels.map((label, index) => `${label}: ${day.replies[index]}`).join(' · ');
    track.title = breakdown;
    track.setAttribute('role', 'img');
    track.setAttribute('aria-label', breakdown);
    day.replies.forEach(value => {
      const segment = el('span', null, 'activity-segment');
      segment.style.flexBasis = `${value / max * 100}%`;
      track.append(segment);
    });
    row.append(el('time', shortDate.format(new Date(day.date))), track, el('span', totals[i]));
    return row;
  });
  host.replaceChildren(legend, ...rows);
}

function renderLogs() {
  const host = $('logs'), meta = $('log-count');
  const selected = $('log-level').value;
  const query = $('log-query').value.trim().toLocaleLowerCase('ru');
  const matched = events.filter(event => (!selected || selected.split(',').includes(event.level)) &&
    (!query || `${event.time} ${event.logger} ${event.message}`.toLocaleLowerCase('ru').includes(query)));
  meta.textContent = logsAvailable ? `Показано ${matched.length} из ${events.length} · предупреждения: ${events.filter(e => e.level === 'WARN').length} · ошибки: ${events.filter(e => e.level === 'ERROR').length}` : 'Файл журнала пока недоступен.';
  if (!matched.length) return empty(host, events.length ? 'Нет записей по этим фильтрам.' : 'Записей пока нет.');
  const open = new Set([...host.querySelectorAll('details[open]')].map(d => d.dataset.key));
  const scroll = host.scrollTop;
  host.replaceChildren(...matched.map(event => {
    const details = el('details', null, `log-row ${event.level.toLowerCase()}`);
    details.dataset.key = `${event.time}|${event.logger}|${event.message}`;
    details.open = open.has(details.dataset.key);
    const summary = el('summary');
    summary.append(el('span', event.level === 'OTHER' ? '—' : event.level, 'log-level'),
      el('time', event.time, 'log-time'), el('span', event.message.split('\n')[0], 'log-preview'));
    details.append(summary, el('div', event.logger, 'log-component'), el('pre', event.message));
    return details;
  }));
  host.scrollTop = scroll;
}

const loaders = {
  home: async (signal, data, force) => {
    const [state, queue] = await Promise.all([api('/api/mood', signal), api('/api/queue', signal)]);
    if (!signal.aborted) { renderHome(state, queue); await refreshAvatar(signal, force); }
  },
  dashboard: async (signal, data) => {
    const [state, schedule] = await Promise.all([api('/api/mood', signal), api('/api/schedule', signal)]);
    if (!signal.aborted) { renderState(state, data); renderSchedule(schedule); }
  },
  thoughts: async signal => {
    const [memory, diary] = await Promise.all([api('/api/working-memory', signal), api('/api/diary?limit=16', signal)]);
    if (!signal.aborted) renderMemory(memory, diary);
  },
  relationships: async signal => { const data = await api('/api/relationships', signal); if (!signal.aborted) renderPeople(data); },
  stats: async signal => { const data = await api('/api/stats', signal); if (!signal.aborted) renderActivity(data); },
  logs: async signal => {
    const data = await api('/api/logs', signal);
    if (!signal.aborted) { logsAvailable = data.available; events = data.events; renderLogs(); }
  }
};

async function refresh(force = false) {
  clearTimeout(timer);
  pending?.abort();
  pending = new AbortController();
  const signal = pending.signal, version = ++revision;
  const active = page;
  try {
    const data = await api('/api/status', signal);
    if (signal.aborted) return;
    status(data);
    await loaders[active](signal, data, force);
    if (!signal.aborted) $('request-error').hidden = true;
  } catch (error) {
    if (!signal.aborted) {
      $('request-error').textContent = `Не удалось обновить раздел (${error.message}).`;
      $('request-error').hidden = false;
    }
  } finally {
    if (version === revision && !document.hidden) {
      timer = setTimeout(refresh, ['home', 'dashboard', 'logs'].includes(active) ? 5000 : 30000);
    }
  }
}

function navigate() {
  page = pages[location.pathname] || 'home';
  $('section-name').textContent = titles[page];
  $('request-error').hidden = true;
  panels.forEach(panel => { panel.hidden = panel.dataset.panel !== page; });
  document.querySelectorAll('nav [data-page]').forEach(link => {
    if (link.dataset.page === page) link.setAttribute('aria-current', 'page');
    else link.removeAttribute('aria-current');
  });
  refresh(true);
}

document.addEventListener('click', event => {
  const link = event.target.closest('a[data-page]');
  if (!link || event.altKey || event.ctrlKey || event.metaKey || event.shiftKey || event.button !== 0) return;
  event.preventDefault();
  if (location.pathname !== link.pathname) history.pushState(null, '', link.pathname);
  navigate();
  window.scrollTo(0, 0);
});
window.addEventListener('popstate', navigate);
document.addEventListener('visibilitychange', () => {
  if (document.hidden) { clearTimeout(timer); pending?.abort(); }
  else refresh();
});
$('log-query').addEventListener('input', renderLogs);
$('log-level').addEventListener('change', renderLogs);
$('log-refresh').addEventListener('click', () => refresh(true));
function updateClock() { $('clock').textContent = dateTime.format(Date.now() + clockOffset); }
updateClock();
setInterval(updateClock, 10_000);
navigate();

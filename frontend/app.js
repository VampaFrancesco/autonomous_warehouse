import {element, icon, initMap, renderMap} from './map.js';

const $ = id => document.getElementById(id);
const phases = {
    QUEUED: 'In coda', ASSIGNED: 'Assegnata', TO_DEPOT: 'Verso il deposito',
    TO_STATION: 'Verso il picking', PICKING: 'Picking', RETURNING: 'Rientro',
    SUSPENDED: 'Sospesa', COMPLETED: 'Completata', CANCELLED: 'Annullata'
};
const robotStates = {
    IDLE: 'Disponibile', MOVING: 'In movimento', CARRYING: 'In trasporto',
    PICKING: 'Picking', CHARGING: 'In ricarica', WAITING: 'In attesa', ERROR: 'Errore'
};
const active = job => !['COMPLETED', 'CANCELLED'].includes(job.status);
const coords = p => p ? '(' + p.x + ', ' + p.y + ')' : '—';
let state, timer, feedbackTimer, busy = false, playing = false;

function notify(message) {
    clearTimeout(feedbackTimer);
    $('feedback').textContent = message;
    $('feedback').hidden = false;
    feedbackTimer = setTimeout(() => $('feedback').hidden = true, 3300);
}

function initScenario(scenario) {
    initMap(scenario, showRobot);
    $('containers').replaceChildren();
    for (const {container} of scenario.depots) {
        const label = element('label');
        const radio = element('input');
        radio.type = 'radio';
        radio.name = 'container';
        radio.value = container;
        radio.checked = !$('containers').childElementCount;
        label.append(radio, icon('box'), element('b', container), element('i'));
        $('containers').append(label);
    }
}

function fleetData() {
    const {snapshot, scenario, missions} = state;
    return scenario.robots.map(({id}, index) => {
        const robot = snapshot.robots.find(r => r.robotId === id);
        const job = missions.find(m => m.robotId === id && active(m));
        const position = robot?.position ?? snapshot.unavailableRobotPositions?.[id];
        const color = index % 2 ? '#8550e9' : '#2263ed';
        const status = !robot ? 'Telemetria assente' : job ? phases[job.status] : robotStates[robot.status];
        return {id, robot, position, color, job, status};
    });
}

function robotRow({id, robot, color, status, job}) {
    const row = element('button', '', 'robot-row');
    row.style.setProperty('--robot', color);
    row.onclick = () => showRobot(id);
    const image = element('span', '', 'portrait');
    image.append(icon('robot', true));
    const details = element('span', '', 'details');
    const warning = !robot || robot.status === 'ERROR' || job?.status === 'SUSPENDED';
    details.append(element('b', 'Robot ' + id), element('span', status, warning ? 'warning' : job ? 'moving' : ''));
    const battery = element('span', '', 'energy');
    if (robot) {
        const level = Math.round(robot.energy / state.scenario.capacity * 100);
        const track = element('span', '', 'track');
        track.style.setProperty('--level', level + '%');
        battery.classList.toggle('low', level <= 20);
        battery.append(icon('battery'), level + '%', track);
    } else battery.textContent = '—';
    row.append(image, details, battery);
    return row;
}

function showRobot(id) {
    const {robot, position, status, job} = fleetData().find(r => r.id === id);
    $('robot-title').textContent = 'Robot ' + id;
    const values = [
        ['Stato', status], [robot ? 'Posizione (x, y)' : 'Ultima posizione nota', coords(position)],
        ['Energia', robot ? robot.energy + ' / ' + state.scenario.capacity : '—'],
        ['Carico', robot ? robot.load || 'Nessuno' : '—'], ['Postazione', job?.stationId || '—'],
        ['Ultimo esito', {EXECUTED: 'Eseguito', ACCEPTED: 'Accettato', REJECTED: 'Rifiutato'}[robot?.lastResult?.status] || '—'], ['Tick', state.snapshot.tick]
    ];
    $('telemetry').replaceChildren(...values.flatMap(([k, v]) => [element('dt', k), element('dd', v)]));
    openDialog('robot-dialog');
}

function missionRow(job) {
    const row = element('div', '', 'job');
    const name = element('b', 'Contenitore ' + job.containerId);
    name.prepend(icon('box'));
    name.title = job.orderId;
    const destination = job.robotId ? job.robotId + ' → ' + job.stationId : 'Attesa robot';
    const events = (job.events || []).map(e =>
        (e.type === 'DELIVERY_CONFIRMED' ? 'Consegna' : 'Rientro') + ' al tick ' + e.tick);
    row.append(name, element('span', destination), element('span', phases[job.status], 'phase ' + job.status),
        element('span', events.join('  ·  ') || '—'));
    return row;
}

function renderMissions() {
    if (!state) return;
    const {queue, missions} = state;
    const jobs = [...queue, ...missions.slice().reverse()];
    const filtered = {
        all: jobs, active: missions.filter(active), queued: queue,
        done: missions.filter(m => m.status === 'COMPLETED').reverse()
    }[$('filter').value];
    $('count').textContent = filtered.length;
    $('missions').replaceChildren(...filtered.map(missionRow));
    if (!filtered.length) {
        const empty = element('p', jobs.length ? 'Nessuna missione per questo filtro.' : 'Nessuna missione. Avvia un ordine per iniziare.');
        empty.prepend(icon('inbox'));
        $('missions').append(empty);
    }
}

function render() {
    const fleet = fleetData();
    $('tick').textContent = state.snapshot.tick;
    $('events').title = state.supportsEvents === false ? 'Richiede un coordinatore aggiornato' : 'Programma un evento';
    $('fleet-count').textContent = fleet.length + ' robot';
    $('fleet').replaceChildren(...fleet.map(robotRow));
    renderMap(state, fleet);
    renderMissions();
}

function controls() {
    const ready = state && $('error').hidden && !busy;
    $('play').disabled = !playing && !ready;
    $('play').replaceChildren(icon(playing ? 'pause' : 'play'), playing ? 'Pausa' : 'Riproduci');
    $('status').textContent = playing ? 'In corso' : 'In pausa';
    $('status').classList.toggle('running', playing);
    $('step').disabled = !ready || playing;
    $('start').disabled = $('reset').disabled = !ready;
    $('events').disabled = !ready;
    $('retry').disabled = busy;
}

function setPlayback(on) {
    playing = on;
    clearTimeout(timer);
    controls();
    if (playing && !busy) timer = setTimeout(() => update('tick'), state.scenario.tickSeconds * 1000 / $('speed').value);
}

async function api(path, body) {
    const options = body === undefined ? {} : {
        method: 'POST', headers: {'Content-Type': 'application/json'}, body: JSON.stringify(body)
    };
    const response = await fetch('/api/' + path, options);
    if (response.status === 204) return;
    const data = await response.json();
    if (!response.ok) throw new Error(data.message || response.statusText);
    return data;
}

function planOrders() {
    return api('orders/plan', {runId: state.snapshot.runId, dispatchCommands: false});
}

function newOrderId() {
    if (typeof crypto.randomUUID === 'function') return 'O-' + crypto.randomUUID();
    // Anche su HTTP locale possiamo generare un ID con 16 byte casuali.
    const bytes = crypto.getRandomValues(new Uint8Array(16));
    return 'O-' + Array.from(bytes, byte => byte.toString(16).padStart(2, '0')).join('');
}

async function submitOrder() {
    const {runId, tick} = state.snapshot;
    const containerId = new FormData($('order')).get('container');
    const order = {runId, orderId: newOrderId(), containerId,
        priority: 'ORDINARY', arrivalTick: tick, deadline: tick + 20};
    const repeat = $('repeat').checked;
    await api('orders', order);
    const replay = repeat && (await api('orders', order)).replayed;
    const plan = await planOrders();
    const queued = plan.remainingQueue.some(item => item.orderId === order.orderId);
    notify((queued ? 'Ordine in coda' : 'Missione avviata') + (replay ? ' · Doppio invio riconosciuto' : ''));
    if (matchMedia('(max-width: 900px)').matches) $('overview').scrollIntoView();
    playing = true;
}

async function update(action) {
    if (busy) return;
    busy = true;
    clearTimeout(timer);
    controls();
    try {
        if (action === 'order') await submitOrder();
        if (action === 'reset') {
            playing = false;
            await api('coordinator/reset?runId=' + encodeURIComponent(state.snapshot.runId), {});
            $('filter').value = 'all';
            notify('Simulazione azzerata');
        }
        if (action === 'tick') {
            await api('coordinator/tick', {});
            if (state.queue.length) await planOrders();
        }
        const data = await api('coordinator/state');
        if (!state || JSON.stringify(data.scenario) !== JSON.stringify(state.scenario)) initScenario(data.scenario);
        if ((action === 'order' || state?.missions.some(active)) && !data.missions.some(active)) playing = false;
        state = data;
        $('connection').textContent = 'Connesso';
        $('connection').className = 'online';
        $('error').hidden = true;
        render();
    } catch (error) {
        playing = false;
        $('connection').textContent = 'Errore';
        $('connection').className = '';
        $('error').firstElementChild.textContent = error.message;
        $('error').hidden = false;
    } finally {
        busy = false;
        setPlayback(playing);
    }
}

function openDialog(id) {
    setPlayback(false);
    $(id).showModal();
}

function eventFields() {
    const {stations, robots, width, height, capacity} = state.scenario;
    const type = $('type').value;
    const cell = type === 'CELL_CLOSURE';
    const station = type === 'STATION_CLOSURE';
    const battery = type === 'BATTERY_CHANGE';
    $('target-label').textContent = cell ? 'Cella (x, y)' : station ? 'Postazione' : 'Robot';
    $('energy-field').hidden = !battery;
    $('energy').disabled = !battery;
    $('energy').required = battery;
    $('energy').max = capacity;
    const targets = cell ? Array.from({length: width * height}, (_, i) => {
        const p = {x: i % width, y: Math.floor(i / width)};
        return new Option(coords(p), JSON.stringify(p), false, p.x === 2 && p.y === 1);
    }) : (station ? stations : robots).map(r => new Option(r.id, r.id));
    $('target').replaceChildren(...targets);
}

$('events').onclick = () => {
    if (state.supportsEvents === false) {
        notify('Eventi non disponibili. Il coordinatore Docker in uso richiede un aggiornamento.');
        return;
    }
    $('at').min = state.snapshot.tick + 1;
    $('at').value = state.snapshot.tick + 3;
    $('event-error').textContent = '';
    eventFields();
    openDialog('event-dialog');
};
$('type').onchange = eventFields;
$('event-form').onsubmit = async e => {
    e.preventDefault();
    const type = $('type').value;
    const target = $('target').value;
    const event = {type, tick: $('at').valueAsNumber};
    if (type === 'CELL_CLOSURE') event.cell = JSON.parse(target);
    else if (type === 'STATION_CLOSURE') event.stationId = target;
    else event.robotId = target;
    if (type === 'BATTERY_CHANGE') event.energy = $('energy').valueAsNumber;
    const submit = $('event-form').querySelector('button');
    if (submit.disabled) return;
    submit.disabled = true;
    try {
        await api('coordinator/events', event);
        $('event-dialog').close();
        notify('Evento programmato per il tick ' + event.tick);
    } catch (error) {
        $('event-error').textContent = error.message;
    } finally {
        submit.disabled = false;
    }
};

for (const dialog of document.querySelectorAll('dialog')) {
    dialog.querySelector('.icon').onclick = () => dialog.close();
}
$('guide').onclick = () => openDialog('help-dialog');
$('filter').onchange = renderMissions;
$('routes').onchange = () => $('map').classList.toggle('hide-paths', !$('routes').checked);
$('expand').onclick = () => {
    const expanded = $('map-panel').classList.toggle('expanded');
    $('expand').replaceChildren(icon(expanded ? 'close' : 'expand'));
    $('expand').title = expanded ? 'Riduci mappa' : 'Ingrandisci mappa';
    $('expand').setAttribute('aria-label', $('expand').title);
    for (const el of document.querySelectorAll('header, .toolbar, aside, #history')) el.inert = expanded;
};
document.addEventListener('keydown', e => {
    if (e.key === 'Escape' && !document.querySelector('dialog[open]') && $('map-panel').classList.contains('expanded')) $('expand').click();
});
$('order').onsubmit = event => {
    event.preventDefault();
    update('order');
};
$('play').onclick = () => setPlayback(!playing);
$('step').onclick = () => update('tick');
$('speed').onchange = () => setPlayback(playing);
$('reset').onclick = () => update('reset');
$('retry').onclick = () => update('state');
update('state');

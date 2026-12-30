const $ = id => document.getElementById(id);
const phases = {
    QUEUED: 'In coda', ASSIGNED: 'Assegnata', TO_DEPOT: 'Verso il deposito',
    TO_STATION: 'Verso il banco', PICKING: 'Picking', RETURNING: 'Rientro',
    SUSPENDED: 'Sospesa', COMPLETED: 'Completata', CANCELLED: 'Annullata'
};
const active = job => !['COMPLETED', 'CANCELLED'].includes(job.status);
const vehicles = new Map();
let state, timer, busy = false, playing = false;

function element(tag, text = '', className = '') {
    const node = document.createElement(tag);
    node.textContent = text;
    node.className = className;
    return node;
}

function icon(name) {
    const svg = document.createElementNS('http://www.w3.org/2000/svg', 'svg');
    const use = document.createElementNS(svg.namespaceURI, 'use');
    use.setAttribute('href', '#' + name);
    svg.setAttribute('aria-hidden', 'true');
    svg.append(use);
    return svg;
}

function initMap({width, height, depots, stations, parking, charger, blockedEdges}) {
    const map = $('map');
    map.style.setProperty('--w', width);
    map.style.setProperty('--h', height);
    for (let i = 0; i < width * height; i++) map.append(element('div', '', 'cell'));
    const cell = ({x, y}) => map.children[y * width + x];
    function mark(position, type, symbol, label) {
        const tile = cell(position);
        tile.classList.add(type);
        const marker = element('div', label, 'marker ' + type);
        marker.prepend(icon(symbol));
        tile.append(marker);
    }
    mark(parking, 'utility', 'parking', 'Parcheggio');
    mark(charger, 'utility', 'charge', 'Ricarica');
    for (const {id, cell, container} of depots) {
        mark(cell, 'depot', 'cube', id);
        const label = element('label', container);
        const radio = element('input');
        radio.type = 'radio';
        radio.name = 'container';
        radio.value = container;
        radio.checked = !$('containers').childElementCount;
        label.prepend(radio, icon('cube'));
        $('containers').append(label);
    }
    for (const station of stations) mark(station.cell, 'station', 'station', station.id);
    for (const {first, second} of blockedEdges) {
        const origin = first.x + first.y < second.x + second.y ? first : second;
        cell(origin).append(element('i', '', first.y === second.y ? 'stripe vertical' : 'stripe'));
    }
}

function renderRobot({robotId, position, load, energy, status}) {
    const {width, height, capacity} = state.scenario;
    if (!vehicles.has(robotId)) {
        const node = element('div', '', 'vehicle');
        node.append(icon('bot'), element('b'));
        vehicles.set(robotId, node);
        $('map').append(node);
    }
    const node = vehicles.get(robotId);
    node.style.left = position.x * 100 / width + '%';
    node.style.top = position.y * 100 / height + '%';
    node.classList.toggle('loaded', !!load);
    node.lastChild.textContent = load ? robotId + ' · ' + load : robotId;
    node.title = robotId + ' (' + position.x + ', ' + position.y + ')';
    const mission = state.missions.find(job => job.robotId === robotId && active(job));
    const details = element('div');
    const label = mission ? phases[mission.status] + ' · ' + mission.containerId :
        (status === 'IDLE' ? 'Disponibile' : status);
    details.append(element('strong', robotId), element('span', label));
    const battery = element('div', Math.round(100 * energy / capacity) + '%', 'energy');
    const meter = element('meter');
    meter.max = capacity;
    meter.value = energy;
    meter.setAttribute('aria-label', 'Batteria ' + robotId);
    battery.append(meter);
    const row = element('div', '', 'robot-row');
    row.append(icon('bot'), details, battery);
    return row;
}

function renderJob(job) {
    const row = element('div', '', 'job');
    const name = element('b', 'Contenitore ' + job.containerId);
    name.title = job.orderId;
    const route = job.robotId ? job.robotId + ' → ' + job.stationId : 'Attesa robot';
    const events = (job.events || []).map(event =>
        (event.type === 'DELIVERY_CONFIRMED' ? 'Consegna' : 'Rientro') + ' · T' + event.tick);
    row.append(name, element('span', route), element('em', phases[job.status],
        job.status === 'COMPLETED' ? 'done' : ''), element('span', events.join('  /  ') || '—'));
    return row;
}

function render() {
    const {snapshot, missions, queue} = state;
    $('tick').textContent = 'Tick ' + snapshot.tick;
    const tiles = $('map').children;
    const tile = cell => tiles[cell.y * state.scenario.width + cell.x];
    for (const cell of $('map').querySelectorAll('.closed')) cell.classList.remove('closed');
    for (const cell of snapshot.blockedCells) tile(cell).classList.add('closed');
    for (const station of state.scenario.stations) {
        if (snapshot.unavailableStations.includes(station.id)) tile(station.cell).classList.add('closed');
    }
    const offline = Object.keys(snapshot.unavailableRobotPositions);
    for (const [id, vehicle] of vehicles) vehicle.classList.toggle('offline', offline.includes(id));
    $('fleet').replaceChildren(...snapshot.robots.map(renderRobot),
        ...offline.map(id => element('div', id + ' · Telemetria assente', 'robot-row')));
    const jobs = [...queue, ...missions.slice().reverse()];
    const count = missions.filter(active).length;
    $('counts').textContent = count + (count === 1 ? ' attiva' : ' attive') + ' · ' + queue.length + ' in coda';
    $('missions').replaceChildren(...jobs.map(renderJob));
    if (!jobs.length) $('missions').append(element('p', 'Scegli un contenitore per iniziare la prima missione.'));
}

function controls() {
    const ready = state && $('error').hidden;
    $('play').disabled = !playing && (busy || !ready || !state.missions.some(active));
    $('play').replaceChildren(icon(playing ? 'pauseIcon' : 'playIcon'), playing ? 'Pausa' : 'Riproduci');
    $('step').disabled = !ready || busy || playing;
    $('start').disabled = $('reset').disabled = !ready || busy;
    $('retry').disabled = busy;
}

function schedule() {
    clearTimeout(timer);
    controls();
    if (playing && !busy) timer = setTimeout(() => update('tick'), state.scenario.tickSeconds * 1000 / $('speed').value);
}

async function api(path, body) {
    const options = body === undefined ? {} : {
        method: 'POST', headers: {'Content-Type': 'application/json'}, body: JSON.stringify(body)
    };
    const response = await fetch('/api/' + path, options);
    const data = await response.json();
    if (!response.ok) throw new Error(data.message || response.statusText);
    return data;
}

function planOrders() {
    return api('orders/plan', {runId: state.snapshot.runId, dispatchCommands: false});
}

async function submitOrder() {
    const {runId, tick} = state.snapshot;
    const containerId = new FormData($('order')).get('container');
    const order = {runId, orderId: 'O-' + crypto.randomUUID(), containerId,
        priority: 'ORDINARY', arrivalTick: tick, deadline: tick + 20};
    await api('orders', order);
    const replay = $('repeat').checked && (await api('orders', order)).replayed;
    await planOrders();
    $('feedback').textContent = replay ? 'Doppio invio riconosciuto · 1 solo ordine' : 'Ordine inviato';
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
            await api('coordinator/reset?runId=' + encodeURIComponent(state.snapshot.runId), {});
            $('feedback').textContent = 'Simulazione azzerata.';
        }
        if (action === 'tick') {
            await api('coordinator/tick', {});
            if (state.queue.length) await planOrders();
        }
        const data = await api('coordinator/state');
        if (!state) initMap(data.scenario);
        state = data;
        $('connection').textContent = 'Connesso';
        $('connection').className = 'online';
        $('error').hidden = true;
        if (!state.missions.some(active)) playing = false;
        render();
    } catch (error) {
        playing = false;
        $('connection').textContent = 'Errore';
        $('connection').className = '';
        $('error').firstElementChild.textContent = error.message;
        $('error').hidden = false;
    } finally {
        busy = false;
        schedule();
    }
}

$('order').onsubmit = event => {
    event.preventDefault();
    update('order');
};
$('play').onclick = () => { playing = !playing; schedule(); };
$('step').onclick = () => update('tick');
$('speed').onchange = schedule;
$('reset').onclick = () => update('reset');
$('retry').onclick = () => update('state');
update('state');

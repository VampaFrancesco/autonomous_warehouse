const map = document.getElementById('map');
const vehicles = new Map();
const tiles = [];
const svgNS = 'http://www.w3.org/2000/svg';
const paths = document.createElementNS(svgNS, 'svg');

export function element(tag, text = '', className = '') {
    const node = document.createElement(tag);
    node.textContent = text;
    node.className = className;
    return node;
}

export function icon(name, illustration = false) {
    const svg = document.createElementNS(svgNS, 'svg');
    const use = document.createElementNS(svgNS, 'use');
    use.setAttribute('href', (illustration ? '/units.svg#' : '/icons.svg#') + name);
    svg.setAttribute('aria-hidden', 'true');
    svg.append(use);
    return svg;
}

export function initMap({width, height, depots, stations, parking, charger}, showRobot) {
    map.replaceChildren();
    tiles.length = 0;
    vehicles.clear();
    map.style.setProperty('--w', width);
    map.style.setProperty('--h', height);
    for (let y = 0; y < height; y++) {
        for (let x = 0; x < width; x++) {
            const cell = element('div', '', 'cell');
            cell.title = 'Cella (' + x + ', ' + y + ')';
            if (!y) cell.append(element('span', x, 'axis x'));
            if (!x) cell.append(element('span', y, 'axis y'));
            map.append(cell);
            tiles.push(cell);
        }
    }
    function mark({x, y}, type, label) {
        const cell = tiles[y * width + x];
        const marker = element('div', '', 'marker ' + type);
        marker.append(icon(type, true), element('span', label));
        cell.append(marker);
        cell.title += ' · ' + label;
    }
    mark(parking, 'parking', 'Parcheggio');
    mark(charger, 'charge', 'Ricarica');
    for (const depot of depots) mark(depot.cell, 'depot', depot.id);
    for (const station of stations) mark(station.cell, 'station', station.id);
    paths.classList.add('paths');
    paths.setAttribute('viewBox', '0 0 ' + width * 100 + ' ' + height * 100);
    paths.setAttribute('preserveAspectRatio', 'none');
    paths.setAttribute('aria-hidden', 'true');
    map.append(paths);
    map.onclick = event => {
        const robot = event.target.closest('.vehicle');
        if (robot) showRobot(robot.dataset.id);
    };
}

function drawPath(job, position, color) {
    if (!job || job.status === 'SUSPENDED' || job.status === 'PICKING') return;
    let route = job.pickupPath.concat(job.deliveryPath.slice(1));
    if (job.status === 'TO_STATION') route = job.deliveryPath;
    if (job.status === 'RETURNING') route = job.returnPath ?? [...job.deliveryPath].reverse();
    const index = route.findIndex(p => p.x === position.x && p.y === position.y);
    if (index < 0 || index === route.length - 1) return;
    const line = document.createElementNS(svgNS, 'polyline');
    line.setAttribute('points', route.slice(index).map(p => [100 * p.x + 50, 100 * p.y + 44].join(',')).join(' '));
    line.style.stroke = color;
    paths.append(line);
}

export function renderMap({scenario, snapshot}, fleet) {
    const tile = cell => tiles[cell.y * scenario.width + cell.x];
    paths.replaceChildren();
    for (const cell of tiles) cell.classList.remove('occupied', 'closed');
    for (const bar of map.querySelectorAll('.stripe')) bar.remove();
    for (const cell of snapshot.blockedCells ?? []) tile(cell).classList.add('closed');
    for (const station of scenario.stations) {
        if (snapshot.unavailableStations?.includes(station.id)) tile(station.cell).classList.add('closed');
    }
    for (const {first, second} of [...scenario.blockedEdges, ...(snapshot.blockedEdges ?? [])]) {
        const origin = first.x + first.y < second.x + second.y ? first : second;
        tile(origin).append(element('i', '', first.y === second.y ? 'stripe vertical' : 'stripe'));
    }
    for (const {id, position, color, job, robot} of fleet) {
        if (!vehicles.has(id)) {
            const button = element('button', '', 'vehicle');
            button.dataset.id = id;
            button.append(icon('robot', true), element('span'));
            button.style.setProperty('--unit', color);
            vehicles.set(id, button);
            map.append(button);
        }
        const vehicle = vehicles.get(id);
        vehicle.hidden = !position;
        if (!position) continue;
        tile(position).classList.add('occupied');
        vehicle.style.left = position.x * 100 / scenario.width + '%';
        vehicle.style.top = position.y * 100 / scenario.height + '%';
        vehicle.classList.toggle('offline', !robot);
        vehicle.lastChild.textContent = robot?.load ? id + ' · ' + robot.load : id;
        vehicle.title = id + ' (' + position.x + ', ' + position.y + ') · ' + (robot ? 'Telemetria' : 'Ultima posizione nota');
        if (robot) drawPath(job, position, color);
    }
}

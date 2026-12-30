import {createServer} from 'node:http';
import {readFile} from 'node:fs/promises';

const {HOST = '127.0.0.1', PORT = 3000, COORDINATOR_URL = 'http://127.0.0.1:8080'} = process.env;
const files = new Map([
    ['/index.html', 'text/html'], ['/style.css', 'text/css'],
    ['/app.js', 'text/javascript'], ['/map.js', 'text/javascript'],
    ['/units.svg', 'image/svg+xml'], ['/icons.svg', 'image/svg+xml']
]);
const endpoints = new Set([
    'GET /api/coordinator/state', 'POST /api/coordinator/tick', 'POST /api/coordinator/reset',
    'POST /api/coordinator/events', 'POST /api/orders', 'POST /api/orders/plan'
]);

// Compatibilità con il coordinatore precedente, privo dello stato aggregato.
async function legacyState() {
    async function get(base, path) {
        const response = await fetch(new URL(path, base), {signal: AbortSignal.timeout(10000)});
        if (!response.ok) throw new Error(path);
        return response.json();
    }
    const snapshot = await get(process.env.SIMULATOR_URL, '/api/simulator/snapshot');
    const query = '?runId=' + encodeURIComponent(snapshot.runId);
    const [scenario, queue, missions] = await Promise.all([
        readFile(process.env.SCENARIO_FILE, 'utf8'),
        get(COORDINATOR_URL, '/api/orders' + query + '&currentTick=' + snapshot.tick),
        get(COORDINATOR_URL, '/api/orders/missions' + query)
    ]);
    const supportsEvents = snapshot.blockedCells !== undefined;
    return {scenario: JSON.parse(scenario), snapshot, queue, missions, supportsEvents};
}

createServer(async (req, res) => {
    res.setHeader('Cache-Control', 'no-store');
    try {
        const {pathname, search} = new URL(req.url, 'http://localhost');
        const path = pathname === '/' ? '/index.html' : pathname;
        if (req.method === 'GET' && files.has(path)) {
            const content = await readFile(new URL('.' + path, import.meta.url));
            res.writeHead(200, {'Content-Type': files.get(path) + '; charset=utf-8'});
            return res.end(content);
        }
        if (!endpoints.has(req.method + ' ' + path)) return res.writeHead(404).end();
        const post = req.method === 'POST';
        if (post && req.headers['content-type']?.split(';')[0] !== 'application/json') {
            return res.writeHead(415).end();
        }
        const response = await fetch(new URL(path + search, COORDINATOR_URL), {
            method: req.method,
            headers: {'Content-Type': 'application/json'},
            body: post ? req : undefined,
            duplex: 'half',
            signal: AbortSignal.timeout(10000)
        });
        const data = await response.text();
        if (path === '/api/coordinator/state' && response.status === 404 &&
                process.env.SIMULATOR_URL && process.env.SCENARIO_FILE) {
            const state = await legacyState();
            res.writeHead(200, {'Content-Type': 'application/json'});
            return res.end(JSON.stringify(state));
        }
        res.writeHead(response.status, {'Content-Type': 'application/json'});
        res.end(data);
    } catch {
        res.writeHead(502, {'Content-Type': 'application/json'});
        res.end(JSON.stringify({message: 'Servizio non disponibile. Controlla il coordinatore e i file del frontend.'}));
    }
}).listen(Number(PORT), HOST, () => console.log('Dashboard su http://' + HOST + ':' + PORT));

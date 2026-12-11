# Autonomous Warehouse

Progetto SE4AS per simulare il trasporto parts-to-picker. Il primo incremento esegue il flusso nominale con due profili Spring Boot in processi separati. Il simulatore Java mantiene la mappa, lo stato della flotta e l'orologio. Il coordinatore riceve snapshot JSON via REST, ordina le missioni, sceglie una coppia robot–postazione e verifica l'esito dei comandi tramite la telemetria.

## Avvio

```sh
docker compose up --build
```

Per eseguire il progetto direttamente servono Java 21 e Maven. Avviare il simulatore e il coordinatore in due terminali.

```sh
mvn verify
java -jar target/autonomous-warehouse-0.1.0-SNAPSHOT.jar --spring.profiles.active=simulator --server.port=8081 --server.address=127.0.0.1
java -jar target/autonomous-warehouse-0.1.0-SNAPSHOT.jar --spring.profiles.active=coordinator --server.port=8080 --server.address=127.0.0.1
```

## Scenario nominale

Ripristinare entrambi i servizi e inviare due volte lo stesso ordine per A. Il simulatore avanza un secondo simulato per ogni richiesta a `/api/tick`.

```sh
curl -fsS -X POST http://localhost:8080/api/reset
for attempt in 1 2; do
  curl -fsS -X POST http://localhost:8080/api/orders \
    -H 'Content-Type: application/json' \
    -d '{"id":"O-1","container":"A","urgent":false,"deadlineTicks":20}'
done
for tick in $(seq 1 15); do
  curl -fsS -X POST http://localhost:8080/api/tick > /dev/null
done
curl -fsS http://localhost:8080/api/state
```

Lo stato finale contiene una sola missione `COMPLETE` e un evento `DELIVERED` seguito da `RETURNED`. Lo stesso ID con un contenitore, un'urgenza o una scadenza diversa restituisce HTTP 409.

La mappa di esempio è in `src/main/resources/scenario.json`. Per caricare un file diverso impostare `WAREHOUSE_SCENARIO=file:/percorso/scenario.json` in entrambi i processi.

## Backlog

- [Sprint 1 · Flusso nominale](https://github.com/VampaFrancesco/autonomous_warehouse/milestone/1)
- [Sprint 2 · Adattamento e coordinamento](https://github.com/VampaFrancesco/autonomous_warehouse/milestone/2)
- [Sprint 3 · Resilienza e supervisione](https://github.com/VampaFrancesco/autonomous_warehouse/milestone/3)
- [Sprint 4 · Valutazione e consegna](https://github.com/VampaFrancesco/autonomous_warehouse/milestone/4)

Gli scenari di guasto, la dashboard, la memorizzazione su volume e il confronto tra le due politiche sono pianificati nelle issue degli sprint 2–4.

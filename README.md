# Autonomous Warehouse

Progetto SE4AS per simulare un magazzino *parts-to-picker*. Due robot mobili trasportano i contenitori alle postazioni di picking e li riportano al deposito, coordinando i movimenti nelle corsie condivise.

## La demo

La demo prevede scenari in cui una corsia si chiude, una postazione diventa indisponibile o un robot perde telemetria. Il Fleet Manager adatta le missioni e i percorsi attraverso il ciclo **MAPE-K**. La dashboard mostra lo stato della flotta, il motivo di ogni decisione e il suo esito.

L'architettura prevede un **simulatore Java**, un **Fleet Manager Spring Boot** e una **dashboard web**. Il repository contiene la base Spring Boot. Lo sviluppo è organizzato nelle [user story](https://github.com/VampaFrancesco/autonomous_warehouse/issues) e negli [sprint](https://github.com/VampaFrancesco/autonomous_warehouse/milestones).

Licenza [MIT](LICENSE).

## Avvio con Docker Compose

Dalla radice del progetto, con Docker in esecuzione, avvia entrambi i servizi con `docker compose up --build`. Il coordinatore risponde su `http://localhost:8080` e comunica con il simulatore sulla rete di Compose. Entrambi caricano lo [scenario demo](src/main/resources/scenario.json).

Quando il coordinatore risponde a `GET /actuator/health`, esegui questi comandi in un altro terminale per resettare lo scenario, provare un ordine per il contenitore A e ripetere l'invio con lo stesso ID.

```sh
warehouse_url=http://localhost:8080
curl -fsS -X POST "$warehouse_url/api/coordinator/reset"

warehouse_order='{"orderId":"O-A","containerId":"A","priority":"ORDINARY","deadline":20}'
curl -fsS -X POST "$warehouse_url/api/orders" -H 'Content-Type: application/json' -d "$warehouse_order"
curl -fsS -X POST "$warehouse_url/api/orders" -H 'Content-Type: application/json' -d "$warehouse_order"
curl -fsS -X POST "$warehouse_url/api/orders/plan"

for warehouse_tick in 1 2 3 4 5 6 7 8 9 10; do
  curl -fsS -X POST "$warehouse_url/api/coordinator/tick" > /dev/null || break
done

curl -fsS "$warehouse_url/api/orders/missions"
```

Il risultato atteso è una missione `COMPLETED` con un evento `DELIVERY_CONFIRMED` e un evento `CONTAINER_RETURNED`. Un nuovo reset azzera la run di prova. Per fermare i container, usa `docker compose down`.

### Programmare un guasto

Con Compose, invia gli eventi a `POST /api/coordinator/events`. In locale, con un solo processo Spring, usa `POST /api/simulator/events` e avanza il tempo con `POST /api/simulator/tick`.

```sh
curl -fsS -X POST 'http://localhost:8080/api/coordinator/events' \
  -H 'Content-Type: application/json' \
  -d '{"type":"CELL_CLOSURE","tick":3,"cell":{"x":2,"y":1}}'
```

Il tick deve essere futuro. `STATION_CLOSURE` richiede `stationId`. `BATTERY_CHANGE` richiede `robotId` e `energy`. `TELEMETRY_LOSS` e `TELEMETRY_RESTORE` richiedono `robotId`. Il simulatore applica gli eventi prima dei comandi del tick e un reset azzera il calendario.

## Avvio locale e scenario alternativo

Con Java 21 e Maven, `mvn spring-boot:run` carica lo [scenario demo](src/main/resources/scenario.json). Per provare un altro layout con lo stesso formato, dalla radice del progetto esegui il comando seguente.

```sh
WAREHOUSE_SCENARIO="file:$PWD/src/test/resources/scenario-alternativo.json" mvn spring-boot:run
```

Spring interrompe l'avvio se la configurazione è invalida. `mvn test` verifica il caricamento dei due layout e il rifiuto delle configurazioni con errori.

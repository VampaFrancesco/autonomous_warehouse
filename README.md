# Autonomous Warehouse

Progetto SE4AS per simulare un magazzino *parts-to-picker*. Due robot mobili trasportano i contenitori alle postazioni di picking e li riportano al deposito, coordinando i movimenti nelle corsie condivise.

## Avvio con Docker Compose

Dalla radice del progetto esegui `docker compose up --build`. Si avviano la [dashboard](frontend/), il simulatore Java, il Fleet Manager Spring Boot e InfluxDB 2. Il container frontend serve la dashboard sulla porta 3000 e inoltra le richieste al coordinatore sulla porta 8080. Il browser usa soltanto le API del coordinatore e degli ordini.

Apri [la demo](http://127.0.0.1:3000/), lascia selezionati **A** e **Invia due volte lo stesso ordine**, poi premi **Avvia missione**. Il coordinatore riceve due richieste con lo stesso ID. Nella sezione **Missioni** vedrai una sola missione, con la consegna al tick 7 e il rientro al tick 10 partendo dal tick 0.

Usa **Pausa** e **+1 tick** per seguire i due tick di picking oppure **Riproduci** per riprendere. **Reset** azzera lo scenario condiviso con le API.

## Come leggere il codice

Parti da [Orchestrator.advanceTick()](src/main/java/it/se4as/warehouse/fleetmanager/Orchestrator.java). Tutte le fasi lavorano sulla stessa [Knowledge](src/main/java/it/se4as/warehouse/fleetmanager/knowledge/Knowledge.java) in memoria. C'è una sola esecuzione attiva. Il reset sostituisce lo stato della flotta e conserva lo storico su disco.

| Fase | Cosa cercare nel codice |
| --- | --- |
| Simulazione | [SimulatorService](src/main/java/it/se4as/warehouse/simulator/SimulatorService.java) avanza il tempo e applica gli eventi programmati prima delle decisioni. |
| Monitor | [Monitor](src/main/java/it/se4as/warehouse/fleetmanager/mape/Monitor.java) valida lo snapshot, controlla la sequenza e aggiorna la Knowledge. |
| Analyze | [Analyzer](src/main/java/it/se4as/warehouse/fleetmanager/mape/Analyzer.java) esamina ogni missione e identifica gli ostacoli al prossimo passo. |
| Plan | [Planner](src/main/java/it/se4as/warehouse/fleetmanager/mape/Planner.java) prepara il passo, cerca eventuali deviazioni con BFS e risolve i conflitti tra robot. |
| Execute | [Executor](src/main/java/it/se4as/warehouse/fleetmanager/mape/Executor.java) invia i comandi e registra gli esiti. Il Monitor verifica gli effetti sullo snapshot finale. |
| Registrazione | [WarehouseLogger](src/main/java/it/se4as/warehouse/reporting/WarehouseLogger.java) salva i dati del tick. |

Prima del primo tick, [OrderBook](src/main/java/it/se4as/warehouse/fleetmanager/planning/OrderBook.java) controlla gli ordini e [AssignmentPlanner](src/main/java/it/se4as/warehouse/fleetmanager/planning/AssignmentPlanner.java) sceglie robot e postazione. Per seguire la demo in codice apri [OrderPlanningIntegrationTest](src/test/java/it/se4as/warehouse/api/OrderPlanningIntegrationTest.java) e cerca `scheduledCellClosureChangesRouteBeforeTheTickCommandsRun`.

### Come sono organizzati i package

- In `api` trovi i controller HTTP del Fleet Manager e del simulatore. `communication` contiene il client del simulatore, i controlli sui messaggi e i report di verifica dei comandi.
- `model` raccoglie i tipi condivisi per lo scenario, gli ordini e i messaggi scambiati.
- In `fleetmanager` l’orchestratore coordina il ciclo. `mape` contiene le quattro fasi, `knowledge` lo stato della run e `planning` gli algoritmi di assegnazione, calcolo dei percorsi, stima energetica e gestione dei conflitti.
- `simulator` gestisce i robot e il tempo simulato. `reporting` registra lo storico su file e le telemetrie su InfluxDB.

## API della demo

Per la demo usa sempre `/api/coordinator`, anche in locale. `GET /api/coordinator/state` restituisce scenario, snapshot, ordini in coda e missioni. Gli endpoint `/api/simulator` agiscono solo sul modello fisico. Chiamarli direttamente durante la demo può disallineare il coordinatore.

### Prova da terminale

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

Per provare la deviazione, inserisci questa richiesta dopo la pianificazione e prima del ciclo della prova precedente. Estendi il ciclo a 14 tick. R1 aggira la cella chiusa passando dalla riga inferiore, consegna al tick 9 e rientra al tick 14.

```sh
curl -fsS -X POST 'http://localhost:8080/api/coordinator/events' \
  -H 'Content-Type: application/json' \
  -d '{"type":"CELL_CLOSURE","tick":3,"cell":{"x":2,"y":1}}'
```

Il tick deve essere futuro. `STATION_CLOSURE` richiede `stationId`. `BATTERY_CHANGE` richiede `robotId` e `energy`. `TELEMETRY_LOSS` e `TELEMETRY_RESTORE` richiedono `robotId`. Il simulatore applica gli eventi prima dei comandi del tick e un reset azzera il calendario.

## Telemetria e file di esecuzione

Apri [InfluxDB](http://127.0.0.1:18086/) con utente `warehouse` e password di demo `warehouse-demo`. In **Data Explorer** scegli il bucket `warehouse`, la misura `robot_telemetry` e il campo `energy`. Filtra per `robotId`, `runId` ed `execution`. Ogni reset genera un nuovo identificativo `execution`, anche riutilizzando lo stesso `runId`. L'asse temporale indica quando è avvenuta la scrittura. Il campo `tick` indica il tempo simulato.

Compose mantiene i dati di InfluxDB e i file del coordinatore in volumi separati. Esegui `docker compose cp coordinator:/app/logs ./warehouse-logs` per copiare lo storico. Ogni cartella contiene `ticks.jsonl` con snapshot, missioni e verifiche e `missions.csv` con stato, consegna e rientro. Se una scrittura su InfluxDB fallisce, il coordinatore segnala l'errore nel log e prosegue. I punti mancanti non vengono reinviati automaticamente.

Le credenziali predefinite servono solo per la demo locale. Puoi impostare `WAREHOUSE_INFLUX_PASSWORD` e `WAREHOUSE_INFLUX_TOKEN` prima della prima inizializzazione del volume. Per cambiare le porte locali usa `WAREHOUSE_FRONTEND_PORT`, `WAREHOUSE_PORT` e `WAREHOUSE_INFLUX_PORT`.

## Avvio locale e scenario alternativo

Con Java 21 e Maven esegui `mvn spring-boot:run` e apri [la stessa dashboard](http://127.0.0.1:8080/). Il ciclo è identico. Il collegamento al simulatore passa da REST in Compose e da una chiamata Java nello stesso processo in locale. In locale puoi attivare i file con `WAREHOUSE_LOGS` e la telemetria con `WAREHOUSE_INFLUX_URL` e `WAREHOUSE_INFLUX_TOKEN`. Per impostazione predefinita la persistenza è attiva solo in Compose.

Il layout predefinito è in [scenario.json](src/main/resources/scenario.json). Per provare l'altro layout usa il comando seguente.

```sh
WAREHOUSE_SCENARIO="file:$PWD/src/test/resources/scenario-alternativo.json" mvn spring-boot:run
```

Spring interrompe l'avvio se la configurazione è invalida. `mvn test` verifica il caricamento dei due layout e il rifiuto delle configurazioni con errori.

## Sviluppare la dashboard

I sorgenti della dashboard sono in [frontend/](frontend/). Maven include HTML, CSS, JavaScript e icone nel JAR durante la build. Con Docker Compose basta il comando di avvio indicato sopra.

Con Compose la cartella `frontend/` è montata in sola lettura nel container. Dopo modifiche a HTML, CSS, JS o SVG ricarica [la dashboard](http://127.0.0.1:3000/). Se modifichi `server.mjs`, esegui `docker compose restart frontend`. Lascia attivo un solo server sulla porta 3000.

In alternativa, con il backend avviato tramite Maven e Docker spento, puoi eseguire `npm start --prefix frontend` dalla radice con Node.js 22 o successivo. Se il backend usa un altro indirizzo, imposta `COORDINATOR_URL`.

Dal menu **Eventi** puoi programmare una chiusura, una variazione della batteria o un’interruzione e un ripristino della telemetria. Per la prova della deviazione, programma la chiusura della cella (2, 1) al tick 3 prima di avviare la missione A. Attiva **Percorsi** per seguire il tragitto aggiornato. Seleziona un robot per vedere i dettagli del tick corrente.

## Sviluppo

Le [user story](https://github.com/VampaFrancesco/autonomous_warehouse/issues) e gli [sprint](https://github.com/VampaFrancesco/autonomous_warehouse/milestones) descrivono il lavoro previsto. La demo copre il ciclo nominale, le deviazioni e i conflitti. Il cambio di postazione, la riassegnazione per energia insufficiente, la gestione completa del rientro della telemetria e il confronto tra politiche sono ancora da completare.

Licenza [MIT](LICENSE).

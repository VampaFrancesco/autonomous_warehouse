# Autonomous Warehouse

Progetto SE4AS per simulare un magazzino *parts-to-picker*. Due robot mobili trasportano i contenitori alle postazioni di picking e li riportano al deposito, coordinando i movimenti nelle corsie condivise.

## La demo

La demo prevede scenari in cui una corsia si chiude, una postazione diventa indisponibile o un robot perde telemetria. Il Fleet Manager adatta le missioni e i percorsi attraverso il ciclo **MAPE-K**. La dashboard mostra lo stato della flotta, il motivo di ogni decisione e il suo esito.

L'architettura prevede un **simulatore Java**, un **Fleet Manager Spring Boot** e una **dashboard web**. Il repository contiene la base Spring Boot. Lo sviluppo è organizzato nelle [user story](https://github.com/VampaFrancesco/autonomous_warehouse/issues) e negli [sprint](https://github.com/VampaFrancesco/autonomous_warehouse/milestones).

Licenza [MIT](LICENSE).

## Caricare uno scenario

Con Java 21 e Maven, `mvn spring-boot:run` carica lo [scenario demo](src/main/resources/scenario.json). Per provare un altro layout con lo stesso formato, dalla radice del progetto esegui il comando seguente.

```sh
WAREHOUSE_SCENARIO="file:$PWD/src/test/resources/scenario-alternativo.json" mvn spring-boot:run
```

Spring interrompe l'avvio se la configurazione è invalida. `mvn test` verifica il caricamento dei due layout e il rifiuto delle configurazioni con errori.

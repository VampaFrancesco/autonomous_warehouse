# Autonomous Warehouse

Progetto SE4AS per simulare un magazzino *parts-to-picker*. Due robot mobili trasportano i contenitori alle postazioni di picking e li riportano al deposito, coordinando i movimenti nelle corsie condivise.

## La demo

La demo prevede scenari in cui una corsia si chiude, una postazione diventa indisponibile o un robot perde telemetria. Il Fleet Manager adatta le missioni e i percorsi attraverso il ciclo **MAPE-K**. La dashboard mostra lo stato della flotta, il motivo di ogni decisione e il suo esito.

L'architettura prevede un **simulatore Java**, un **Fleet Manager Spring Boot** e una **dashboard web**. Il repository contiene la base Spring Boot. Lo sviluppo è organizzato nelle [user story](https://github.com/VampaFrancesco/autonomous_warehouse/issues) e negli [sprint](https://github.com/VampaFrancesco/autonomous_warehouse/milestones).

Licenza [MIT](LICENSE).

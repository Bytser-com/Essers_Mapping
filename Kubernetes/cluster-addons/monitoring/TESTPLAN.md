# Monitoring en logging testen — 164 en 165

De configuratie is aanwezig in Git. Om de stories af te ronden moeten de
dashboardwaarden en logs ook op de echte omgeving gecontroleerd worden.
Een lokale test vervangt die controle niet. Verplaats de tickets zelf op het bord.

## Wat is al aanwezig?

**164 — monitoring:** Prometheus/Grafana, drie dashboards, CPU/RAM per pod,
netwerkmetrics en diskalternatieven, filters, retentie en resourcegrenzen.
De dashboard- en sizingcommits `36e4261`, `699d287`, `ce3fc24` en `871fb67`
zijn al opgenomen in Development en Testing. Runtime-, Version Control- en
SFTPGo-metrics zijn daarna uitgebreid in de commits van 2 december.

**165 — logging:** Loki met een persistent volume en 7 dagen retentie,
Alloy als logcollector en de Loki-databron in Grafana. Deze branch vult
clusterlabels, control-plane-collectie, probes en een apart logdashboard aan.
Configwijzigingen zorgen nu via Kustomize voor een nieuwe podconfiguratie.
Voor 164 krijgen scrape-targets zelf ook een clusterlabel, zodat de `up`-reeksen
in het targetoverzicht bij de gekozen omgeving horen.

## Lokaal controleren vóór de PR

Voer vanuit de repository uit:

```bash
python -m unittest discover -s Scripts/tests -p 'test_monitoring_config.py' -v
python Scripts/smoke-monitoring.py
```

De tweede opdracht vereist lokale Linux-Docker. Hij start alleen eigen tijdelijke
Loki- en Alloy-containers, met de versies uit de manifests. Vier unieke markers
controleren twee gesimuleerde omgevingen en twee pods met dezelfde namen.
Alleen het lokale Loki-adres wordt aangepast. Containers en het testnetwerk worden
na afloop verwijderd. Het resultaat en containerlogs staan onder
`.cache/monitoring-smoke/<run-id>/`. De zeven dagen retentie worden hierbij niet
afgewacht; de echte compactorconfiguratie wordt wel gebruikt.

Voer vóór de PR ook de SonarLint-analyse in de IDE uit. De lokale commandoregelchecks
vervangen die IDE-analyse niet.

## 164 — bestaande tests 169, 170 en 171

Open op de beheer-VM eerst de juiste Kubernetes-context. Controleer met
`kubectl config current-context` welke omgeving actief is.

1. **169 — zichtbare metrics.** Open Grafana op
   `https://monitor-testing.shystack.com/d/essers-k8s-cluster-overview`.
   Selecteer een bestaande namespace en pod. Controleer recente CPU- en
   RAM-waarden; nul is geldig bij een inactieve pod. Controleer netwerkverkeer
   en diskpanelen. Bij ontbrekende pod-diskmetrics gebruik je de beschreven
   PVC- en node-alternatieven. Controleer ook Prometheus-targets, niet alleen
   of de dashboardpagina opent.
2. **170 — filters.** Selecteer één pod en controleer de namen in de legenda.
   Kies daarna een andere pod/namespace. De vorige selectie mag niet blijven
   staan. Herhaal op productie zodra die omgeving beschikbaar is.
3. **171 — grenzen.** Vergelijk de actieve Prometheus-retentie en PVC's met de
   tabel in de README. Controleer CPU/RAM-requests en limits van de draaiende
   monitoringpods. Een bestaand groter volume mag niet stilzwijgend als een
   nieuw kleiner volume gerapporteerd worden.

Handige opdrachten op de beheer-VM:

```bash
kubectl get pods,pvc -n monitoring
kubectl get prometheus -n monitoring -o yaml
kubectl describe pod -n monitoring <podnaam>
kubectl port-forward -n monitoring svc/kube-prometheus-stack-prometheus 9090:9090
```

De laatste opdracht opent Prometheus lokaal op `http://localhost:9090`.
Bekijk daar de targets en de samples. Stop de port-forward daarna met Ctrl+C.

## 165 — bestaande tests 172, 173 en 174

1. **172 — herkenbare logs.** Gebruik een bestaande niet-gevoelige logregel,
   of gebruik de twee kleine testjobs hieronder. Noteer tijdstip,
   omgeving en podnamen. Zoek de markers op
   `https://monitor-testing.shystack.com/d/essers-pod-logs` of in Grafana Explore
   met databron Loki. Controleer de labels `cluster`, `namespace` en `pod`.
2. **173 — logfilters.** Kies namespace `monitoring`, de pod van job A en
   zoektekst `ESSERS-LOG-CHECK-`. Alleen A mag verschijnen. Selecteer daarna
   de pod van B; alleen B mag verschijnen. Herhaal voor productie wanneer die
   beschikbaar is. De clusterkeuzelijst toont alleen labels van werkelijk
   ontvangen logs, geen verzonnen tweede omgeving.
3. **174 — retentie en opslag.** Controleer de actieve Loki-configuratie en
   het PVC. Verwacht: `retention_period: 168h`, `retention_enabled: true`,
   `delete_request_store: filesystem`, 24h index en compactorbestanden op het
   persistente `/var/loki`. Vergelijk ook Loki/Alloy-requests en limits met de
   README. Alleen een ingestelde retentie zonder compactor is onvoldoende.

Optionele testbronnen, uitsluitend op de bewust gekozen cluster:

```bash
kubectl apply -f Kubernetes/cluster-addons/monitoring/tests/log-smoke.yaml
kubectl get pods -n monitoring -l job-name=monitoring-log-check-a
kubectl get pods -n monitoring -l job-name=monitoring-log-check-b
kubectl logs -n monitoring job/monitoring-log-check-a
kubectl logs -n monitoring job/monitoring-log-check-b
```

De jobs stoppen zelf en verdwijnen na tien minuten. Voor een herhaling binnen die
tien minuten verwijder je eerst alleen deze twee testjobs:

```bash
kubectl delete job -n monitoring monitoring-log-check-a monitoring-log-check-b
```

De pipeline start deze testjobs niet automatisch. Om de actieve gegenereerde
Loki-config terug te vinden, lees de ConfigMap-naam bij de volumes in
`kubectl describe statefulset loki -n monitoring` en bekijk die ConfigMap.

## Als Grafana Loki niet kan bereiken

Een Ready-pod bewijst nog niet dat Grafana logs kan opvragen. Controleer op de
beheer-VM eerst de service, de bijbehorende endpoints en de collectorlogs:

```bash
kubectl get pods,svc -n monitoring
kubectl get endpointslice -n monitoring -l kubernetes.io/service-name=loki
kubectl logs -n monitoring statefulset/loki --tail=80
kubectl logs -n monitoring daemonset/alloy-k8s --tail=80
```

Vergelijk het service-adres met de Loki-databron in Grafana. Bekijk daarna de
Grafana-podlogs en de netwerkregels als de verbinding nog faalt. Een 502/503
op het publieke dashboard kan ook door de toegangsroute komen; dat toont op
zichzelf niet aan dat Loki defect is. Open na aanmelden ook
`https://monitor-testing.shystack.com/api/datasources/uid/loki/health` om de
databronstatus te lezen. Beoordeel bij meerdere Alloy-pods de logs van elke
collector.

De clusters gebruiken eigen DNS-domeinen (`essers-k8s-testing.lan` en
`essers-k8s-production.lan`). Daarom gebruiken Alloy en Grafana
`http://loki.monitoring:3100`. Het oude adres met `.svc.cluster.local` bestaat
hier niet en veroorzaakte op Testing `lookup ...: no such host` bij beide.
Pas hiervoor het service-adres aan, niet het DNS-domein van de bestaande cluster.

## Wat bewaren in Jira?

Bewaar per test de gebruikte omgeving, commit/uitrolversie, het tijdstip, selectie
en resultaat. Screenshots mogen rechtstreeks van het dashboard komen; API- of
kubectl-uitvoer is ook bruikbaar. Geen credentials in het bewijs.
Registreer productie niet als geslaagd als alleen testing gecontroleerd is.
De zes bestaande tests blijven beschikbaar; er zijn geen nieuwe nodig.

# Argo CD (GitOps)

Argo CD beheert de applicatie-workloads in `essers-mapping-testing` en `essers-mapping-production` vanuit Git:

- **Testing:** `applications/testing.yaml` volgt branch `Testing` (`Kubernetes/overlays/testing`).
- **Production:** `applications/production.yaml` volgt branch `main` (`Kubernetes/overlays/production`).
- **Sync:** automatisch met `prune: true` en `selfHeal: true`, zodat handmatige wijzigingen in het cluster automatisch teruggezet worden naar Git.
- **Secrets:** `Kubernetes/base/common/secrets.yaml` zit bewust niet in `base/common/kustomization.yaml`. De echte Secrets worden door de cluster-bootstrap (`kubernetes-deploy.yml`) aangemaakt en blijven buiten Git.
- **Images & autoscaling:** `ignoreDifferences` + `RespectIgnoreDifferences=true` zorgen ervoor dat Argo CD geen gevecht aangaat met de image-digests uit `service-cd.yml` of de replica-aantallen van HPA/KEDA. Een `git revert` draait daarom Kubernetes-configuratie terug; image-rollbacks lopen voorlopig nog via de GHCR-digest / `service-cd.yml`.

## Argo CD UI openen (intern, geen publieke URL)

De Argo CD-server draait bewust als `ClusterIP` zonder publieke Ingress of Cloudflare-tunnel. Open de UI veilig via een SSH-tunnel vanaf je eigen laptop:

```bash
ssh -i ~/.ssh/<JOUW_KEY>.pem -L 8080:localhost:8080 <USERNAME>@<RUNNER_IP> \
  "kubectl -n argocd port-forward svc/argocd-server 8080:80"
```

Ga daarna naar `http://localhost:8080`.

Initieel wachtwoord ophalen (gebruikersnaam `admin`):

```bash
kubectl -n argocd get secret argocd-initial-admin-secret \
  -o jsonpath='{.data.password}' | base64 -d && echo
```

## Status controleren via CLI

```bash
kubectl -n argocd get applications
kubectl -n argocd describe application essers-mapping-testing
```

# H.Essers Enterprise Datacenter Handover Overlay (`overlays/datacenter`)

This Kustomize overlay adapts the PoC base manifests for **H.Essers' enterprise multi-node Kubernetes datacenters** supporting workloads ranging from **200 files/day** up to **1,000,000+ files/day**.

> Note: `overlays/testing` and `overlays/production` remain tuned for the single-node 8 vCPU / 8 GiB MiniPC PoC cluster. Use `overlays/datacenter` as the handover baseline for real datacenter deployments.

---

## Pre-Deployment Checklist for H.Essers Platform Team

1. **Enterprise RWX Storage or S3-Backed SFTPGo:**
   - Update `storageClassName` in `patches/resources-patch.yaml` from `longhorn` to your enterprise RWX storage class (e.g., CephFS, NetApp Trident NFS, Azure Files Premium, AWS EFS).
   - **Recommended for sustained 1,000,000+ files/day:** Configure SFTPGo's native S3/MinIO storage backend (zero ext4 inode limits, zero NFS metadata bottlenecks) and decouple ingestion via SFTPGo upload event hooks → RabbitMQ / Kafka / NATS JetStream.
2. **External Secrets & Pinned SSH Host Keys:**
   - Replace `base/common/secrets.yaml` placeholders using External Secrets Operator / HashiCorp Vault / SealedSecrets.
   - Mount pre-generated SSH host keys into `sftp-runtime` / `sftp-shared` (eliminating first-boot key generation races) and mount a `known_hosts` ConfigMap into `runtime-backend` with `SFTP_KNOWN_HOSTS=file:/etc/ssh/known_hosts` (`SFTP_ALLOW_UNKNOWN_KEYS=false` is already enforced in this overlay).
3. **Stuck-File Crash Recovery & Processed File Retention:**
   - **Stuck files in `processing/`** (when a pod crashes or gets OOMKilled mid-conversion) are recovered **automatically** back to `incoming/` by `InterfacePoller.recoverStaleClaims()`.
   - Default stale timeout is `RUNTIME_POLLER_STALE_CLAIM_TIMEOUT_MS=300000` (5 minutes). Set it to `3600000` if you prefer a 1-hour recovery threshold.
   - **Already-processed files** are **never deleted** — they remain archived in daily UTC folders (`processed/YYYY-MM-DD/`, via `SFTP_RUNTIME_PARTITION_PROCESSED_BY_DATE=true`). For sustained 1,000,000 files/day long-term retention, back SFTPGo with S3/MinIO or an enterprise NAS/object archive so inode and disk capacity scale without deleting historical files.
4. **SFTPGo Dynamic User Accounts (Optional):**
   - If customer SFTP users are managed dynamically via SFTPGo's Admin UI/API instead of static `loaddata.json`, switch `SFTPGO_DATA_PROVIDER__DRIVER` from `memory` to managed **PostgreSQL** (never SQLite on RWX).
5. **KEDA & Monitoring Prerequisites:**
   - Ensure `kube-prometheus-stack` (scraping `essers-mapping-runtime` on `:8080/actuator/prometheus` and `essers-mapping-sftp` on `:10000/metrics`) and `kedacore/keda` are installed.
   - `runtime-backend-scaler` automatically scales `runtime-backend` between `3` and `25` replicas (`48` to `400` concurrent workers) based on `max(runtime_sftp_backlog_files)`.
6. **Downstream Egress (US 55):**
   - Append your outbound delivery destination (ERP/WMS/API/SFTP) to `restrict-runtime-backend-egress` in `base/common/network-policies.yaml`.

---

## Offline Validation

```bash
kubectl kustomize Kubernetes/overlays/datacenter
```

# Централен Svod engine в Google Cloud — runbook

Статус: **написан преди първата реална инсталация.** `gcloud` командите са сверени с
референцията на gcloud (09.2026), но никой още не ги е пускал срещу реален проект. Всичко,
отбелязано с **[непроверено]**, трябва да се потвърди при първото качване.

Този документ покрива **само инфраструктурата в GCP**: VM, диск, IP, firewall, snapshot-и.
Самият engine (потребител, ключ, `config.json`, vault, Caddy, systemd, проверка, app) се
инсталира по [`deploy-central-engine-debian.md`](deploy-central-engine-debian.md) т. 1–8. Там
има две малки разлики за GCP, описани в т. 6 по-долу.

## Защо Compute Engine, а не Cloud Run

Engine-ът е процес, който върви постоянно. Vault-ът е git репо на локален диск, до него стои
Lucene индексът (`.svod/`) и file watcher, и engine-ът очаква да е единственият, който пише.

- Cloud Run няма постоянен диск. При рестарт индексът и работното копие изчезват.
- Cloud Run може да пусне втора инстанция. Тогава две копия на vault-а пишат поотделно.
- При scale-to-zero всяка първа заявка чака студен старт (измервали сме 13–48 s).
- Cloud Storage FUSE и Filestore (NFS) не са подходящи за git и Lucene заради заключванията
  на файлове.

Compute Engine VM с persistent disk е същото като VPS. Затова Debian runbook-ът важи.

## 0. Какво трябва

- GCP проект с billing и инсталиран `gcloud` на Mac-а (`gcloud auth login`).
- Домейн, в който можеш да добавиш A запис (напр. `svod.example.com`).
- Размер: **e2-medium** (2 vCPU shared, 4 GB) стига за 10–15 души без Ollama. Ако първото
  индексиране е твърде бавно, `e2-standard-2` (2 vCPU, 8 GB).
- Цена: провери в калкулатора на GCP. Грубо е около $25–30 на месец за e2-medium + 2 диска +
  статичен IP в европейски регион.

Променливи, които ползват всички команди долу:

```bash
PROJECT=my-company-svod
REGION=europe-west3          # Франкфурт; europe-central2 е Варшава
ZONE=europe-west3-a
VM=svod-1

gcloud config set project $PROJECT
gcloud services enable compute.googleapis.com
```

## 1. Статичен IP

```bash
gcloud compute addresses create svod-ip --region=$REGION
gcloud compute addresses describe svod-ip --region=$REGION --format='value(address)'
```

Сложи този IP като **A запис** за `svod.example.com`. Направи го сега. Caddy ще поиска
сертификат при първия старт и DNS-ът трябва вече да сочи към VM-а.

## 2. Отделен диск за данните

Vault-ите, ключовете и конфигът стоят на отделен диск, не на boot диска. Така VM-ът може да се
изтрие и направи наново, без да се пипат данните. Snapshot-ите пък хващат само това, което има
значение.

```bash
gcloud compute disks create svod-data \
  --zone=$ZONE --size=20GB --type=pd-balanced
```

20 GB е с голям запас. Индексът (`.svod/`) е по-голям от самите бележки, но за един фирмен
vault е в порядъка на стотици MB.

## 3. VM-ът

```bash
gcloud compute instances create $VM \
  --zone=$ZONE \
  --machine-type=e2-medium \
  --image-family=debian-12 --image-project=debian-cloud \
  --boot-disk-size=20GB --boot-disk-type=pd-balanced \
  --disk=name=svod-data,device-name=svod-data,mode=rw,boot=no,auto-delete=no \
  --address=svod-ip \
  --tags=svod-web \
  --shielded-secure-boot --shielded-vtpm --shielded-integrity-monitoring
```

- `auto-delete=no`: дискът с данните остава, ако VM-ът бъде изтрит.
- `--tags=svod-web`: по този таг се закача firewall правилото в т. 4.

## 4. Firewall

Навън трябват само 443 и 80. На 80 Caddy минава HTTP challenge-а на Let's Encrypt и
пренасочва към 443. Портовете 7517 и 7518 остават на loopback и не се отварят.

```bash
gcloud compute firewall-rules create svod-allow-web \
  --network=default --direction=INGRESS \
  --allow=tcp:80,tcp:443 \
  --source-ranges=0.0.0.0/0 \
  --target-tags=svod-web
```

**SSH.** Мрежата `default` идва с правило `default-allow-ssh`, което отваря 22 към целия
интернет. По-добре SSH да минава само през IAP:

```bash
gcloud compute firewall-rules create svod-allow-iap-ssh \
  --network=default --direction=INGRESS \
  --allow=tcp:22 \
  --source-ranges=35.235.240.0/20 \
  --target-tags=svod-web

gcloud compute ssh $VM --zone=$ZONE --tunnel-through-iap   # провери, че работи
```

Чак след като SSH през IAP работи, махни общото правило. Това засяга **всички** VM-и в
мрежата `default` на проекта. Ако проектът е само за Svod, това е без значение:

```bash
gcloud compute firewall-rules delete default-allow-ssh
```

## 5. Монтиране на диска с данните

На VM-а (`gcloud compute ssh $VM --zone=$ZONE --tunnel-through-iap`):

```bash
DEV=/dev/disk/by-id/google-svod-data     # device-name от т. 3
sudo mkfs.ext4 -m 0 -E lazy_itable_init=0,lazy_journal_init=0,discard $DEV   # само първия път!
sudo mkdir -p /srv/svod
echo "UUID=$(sudo blkid -s UUID -o value $DEV) /srv/svod ext4 discard,defaults,nofail 0 2" | sudo tee -a /etc/fstab
sudo mount -a
df -h /srv/svod
```

`mkfs` изтрива диска. Пусни го само при първата инсталация. При нов VM със стария диск
пропусни този ред и направи само `fstab` + `mount`. `nofail` пуска VM-а дори ако дискът липсва,
иначе би останал в emergency mode без SSH.

## 6. Engine-ът — по Debian runbook-а, с две разлики

Продължи с [`deploy-central-engine-debian.md`](deploy-central-engine-debian.md) т. 1–8.
Разликите:

1. **Конфигът стои на диска с данните:** `/srv/svod/config.json` вместо `/etc/svod/config.json`.
   Тогава `secrets/` до него е `/srv/svod/secrets` без symlink, и конфигът, и ключовете влизат
   в snapshot-ите. В systemd unit-а: `ExecStart=/srv/svod/engine/bin/SvodEngine /srv/svod/config.json`
   и `ReadWritePaths=/srv/svod`.
2. **`hostId`**: сложи нещо като `"gcp-svod-1"`, за да се вижда в `git log`, че commit-ът идва от
   този сървър.

`useradd --create-home` в т. 1 ще каже, че `/srv/svod` вече съществува. Това е нормално,
защото дискът е монтиран там. `chown -R svod:svod /srv/svod` в същата точка оправя
собствеността.

## 7. Автоматични snapshot-и на диска с данните

```bash
gcloud compute resource-policies create snapshot-schedule svod-daily \
  --region=$REGION \
  --daily-schedule --start-time=01:00 \
  --max-retention-days=14 \
  --on-source-disk-delete=keep-auto-snapshots

gcloud compute disks add-resource-policies svod-data \
  --zone=$ZONE --resource-policies=svod-daily
```

`--start-time` е в UTC (01:00 UTC = 04:00 българско лятно време).

Какво дава това и какво не:

- Snapshot-ът е направен при работещ engine. Това е състояние като след спиране на тока.
  Git понася това. Индексът `.svod/` може да се строи наново, ако е повреден. **[непроверено]**
  дали engine-ът сам вдига повреден Lucene индекс, или трябва да се изтрие `.svod/` на ръка.
- Бележките и без това са в GitHub org репото (backup-ът на engine-а). Snapshot-ите пазят
  **конфига и ключовете**, които в Debian варианта не се пазеха никъде (т. 9 там).
- Който има достъп до snapshot-ите в проекта, има и ключовете на всички хора. Давай роли в
  проекта (`Compute Admin`, `Owner`) само на хората, които администрират сървъра.

Възстановяване: `gcloud compute disks create svod-data-restored --source-snapshot=<име> --zone=$ZONE`,
после VM с `--disk=name=svod-data-restored,device-name=svod-data,...` (така пътят в `fstab`
остава същият, защото `device-name` е същото).

## 8. Проверка

От Mac-а — същите `curl` проверки като т. 7 от Debian runbook-а. Освен тях:

```bash
nc -vz svod.example.com 7517     # трябва да НЕ се свърже — портът не е отворен навън
nc -vz svod.example.com 22       # след т. 4 също не трябва да се свързва директно
```

## 9. Какво още липсва

Същото като т. 9 в Debian runbook-а, с една разлика: backup-ът на конфига и ключовете е
покрит от snapshot-ите (т. 7). Offline работа и SSO все още няма.

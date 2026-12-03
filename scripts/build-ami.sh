#!/usr/bin/env bash
# Bakes the dsp-ocr base AMI once: Ubuntu 24.04 + Java 21 + Tesseract 5 (+English) + AWS CLI v2.
# Nodes started from it only download the application jar at boot (fast start-up).
# If your account cannot create AMIs, skip this: the system then uses stock Ubuntu and installs at boot.
set -euo pipefail
cd "$(dirname "$0")/.."
export AWS_DEFAULT_REGION=${OCR_REGION:-$(aws configure get region || echo us-east-1)}
TYPE=${OCR_INSTANCE_TYPE:-t2.micro}
APP=dsp-ocr

BASE=$(aws ec2 describe-images --owners 099720109477 \
  --filters 'Name=name,Values=ubuntu/images/hvm-ssd-gp3/ubuntu-noble-24.04-amd64-server-*' 'Name=state,Values=available' \
  --query 'sort_by(Images,&CreationDate)[-1].ImageId' --output text)
echo "Base image: $BASE (Ubuntu 24.04), builder type: $TYPE"

USERDATA=$(mktemp)
trap 'rm -f "$USERDATA"' EXIT
{
  cat src/main/resources/bootstrap/install-deps.sh
  cat <<'EOS'
# keep background apt jobs from competing for the single vCPU of the nodes
systemctl disable apt-daily.timer apt-daily-upgrade.timer unattended-upgrades.service || true
apt-get clean
echo "DSP-OCR-AMI-READY"
poweroff
EOS
} > "$USERDATA"

IID=$(aws ec2 run-instances --image-id "$BASE" --instance-type "$TYPE" --count 1 \
  --user-data "file://$USERDATA" \
  --metadata-options HttpTokens=required,HttpEndpoint=enabled \
  --tag-specifications "ResourceType=instance,Tags=[{Key=App,Value=$APP},{Key=Role,Value=AmiBuilder},{Key=Name,Value=$APP-ami-builder}]" \
  --query 'Instances[0].InstanceId' --output text)
echo "Builder instance $IID is installing packages (a few minutes); it powers itself off when done..."

STATE=pending
for _ in $(seq 1 80); do
  sleep 15
  STATE=$(aws ec2 describe-instances --instance-ids "$IID" --query 'Reservations[0].Instances[0].State.Name' --output text)
  [ "$STATE" = stopped ] && break
done
if [ "$STATE" != stopped ]; then
  echo "Builder did not finish (state: $STATE). Last console lines:"
  aws ec2 get-console-output --instance-id "$IID" --latest --output text | tail -40 || true
  aws ec2 terminate-instances --instance-ids "$IID" > /dev/null
  exit 1
fi

NAME="$APP-base-$(date +%Y%m%d-%H%M%S)"
AMI=$(aws ec2 create-image --instance-id "$IID" --name "$NAME" \
  --description "Ubuntu 24.04 + Java 21 + Tesseract 5 + AWS CLI v2 for dsp-ocr" \
  --tag-specifications "ResourceType=image,Tags=[{Key=App,Value=$APP}]" "ResourceType=snapshot,Tags=[{Key=App,Value=$APP}]" \
  --query ImageId --output text)
echo "Creating $AMI ($NAME)..."
S=pending
for _ in $(seq 1 80); do
  sleep 15
  S=$(aws ec2 describe-images --image-ids "$AMI" --query 'Images[0].State' --output text)
  [ "$S" = available ] || [ "$S" = failed ] && break
done
aws ec2 terminate-instances --instance-ids "$IID" > /dev/null
echo "AMI $AMI is $S; builder $IID terminated"
[ "$S" = available ] || exit 1

# keep only the newest base image (old ones cost snapshot storage)
for OLD in $(aws ec2 describe-images --owners self --filters "Name=name,Values=$APP-base-*" \
               --query "Images[?ImageId!='$AMI'].ImageId" --output text); do
  SNAPS=$(aws ec2 describe-images --image-ids "$OLD" --query 'Images[0].BlockDeviceMappings[].Ebs.SnapshotId' --output text)
  aws ec2 deregister-image --image-id "$OLD"
  for SNAP in $SNAPS; do aws ec2 delete-snapshot --snapshot-id "$SNAP"; done
  echo "Removed old image $OLD"
done

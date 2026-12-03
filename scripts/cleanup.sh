#!/usr/bin/env bash
# Removes dsp-ocr runtime resources: all dsp-ocr instances, all dsp-ocr-* queues, job files and logs on S3.
#   --all   also deletes the bucket (with the uploaded jar) and the dsp-ocr-base AMIs + snapshots
#   -y      do not ask for confirmation
set -euo pipefail
export AWS_DEFAULT_REGION=${OCR_REGION:-$(aws configure get region || echo us-east-1)}
ACCT=$(aws sts get-caller-identity --query Account --output text)
BUCKET=${OCR_BUCKET:-dsp-ocr-$ACCT}
ALL=false; YES=false
for a in "$@"; do case "$a" in --all) ALL=true ;; -y|--yes) YES=true ;; esac; done

echo "Will terminate every instance tagged App=dsp-ocr, delete every dsp-ocr-* queue and s3://$BUCKET/ocr/{jobs,managers,logs}/"
$ALL && echo "...and delete the bucket $BUCKET and the dsp-ocr-base AMIs"
if ! $YES; then read -r -p "Continue? [y/N] " r; [ "$r" = y ] || [ "$r" = Y ] || exit 0; fi

IDS=$(aws ec2 describe-instances \
  --filters Name=tag:App,Values=dsp-ocr Name=instance-state-name,Values=pending,running,stopping,stopped \
  --query 'Reservations[].Instances[].InstanceId' --output text)
if [ -n "$IDS" ]; then aws ec2 terminate-instances --instance-ids $IDS > /dev/null; echo "Terminated: $IDS"; fi

for Q in $(aws sqs list-queues --queue-name-prefix dsp-ocr --query 'QueueUrls[]' --output text); do
  [ "$Q" = None ] && continue
  aws sqs delete-queue --queue-url "$Q" && echo "Deleted queue $Q"
done

if aws s3api head-bucket --bucket "$BUCKET" >/dev/null 2>&1; then
  aws s3 rm "s3://$BUCKET/ocr/jobs/" --recursive --quiet
  aws s3 rm "s3://$BUCKET/ocr/managers/" --recursive --quiet
  aws s3 rm "s3://$BUCKET/ocr/logs/" --recursive --quiet
  echo "Removed job files and manager logs from s3://$BUCKET/ocr/"
  if $ALL; then aws s3 rb "s3://$BUCKET" --force && echo "Deleted bucket $BUCKET"; fi
fi

if $ALL; then
  for AMI in $(aws ec2 describe-images --owners self --filters 'Name=name,Values=dsp-ocr-base-*' --query 'Images[].ImageId' --output text); do
    SNAPS=$(aws ec2 describe-images --image-ids "$AMI" --query 'Images[0].BlockDeviceMappings[].Ebs.SnapshotId' --output text)
    aws ec2 deregister-image --image-id "$AMI"
    for SNAP in $SNAPS; do aws ec2 delete-snapshot --snapshot-id "$SNAP"; done
    echo "Deleted AMI $AMI"
  done
fi

#!/usr/bin/env bash
# Shows every dsp-ocr resource: instances (not terminated), queues, S3 objects and AMIs.
set -euo pipefail
export AWS_DEFAULT_REGION=${OCR_REGION:-$(aws configure get region || echo us-east-1)}
ACCT=$(aws sts get-caller-identity --query Account --output text)
BUCKET=${OCR_BUCKET:-dsp-ocr-$ACCT}

echo "== EC2 instances tagged App=dsp-ocr (not terminated) =="
aws ec2 describe-instances \
  --filters Name=tag:App,Values=dsp-ocr Name=instance-state-name,Values=pending,running,shutting-down,stopping,stopped \
  --query 'Reservations[].Instances[].[InstanceId,State.Name,InstanceType,Tags[?Key==`Role`]|[0].Value,Tags[?Key==`Status`]|[0].Value,LaunchTime]' \
  --output table
echo "== SQS queues dsp-ocr-* =="
aws sqs list-queues --queue-name-prefix dsp-ocr --query 'QueueUrls' --output text
echo "== S3 s3://$BUCKET/ocr/ =="
aws s3 ls "s3://$BUCKET/ocr/" --recursive --human-readable || echo "(empty)"
echo "== AMIs dsp-ocr-base-* =="
aws ec2 describe-images --owners self --filters 'Name=name,Values=dsp-ocr-base-*' \
  --query 'Images[].[ImageId,Name,State]' --output table

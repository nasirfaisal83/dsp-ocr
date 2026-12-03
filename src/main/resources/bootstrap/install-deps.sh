#!/bin/bash
# Installs everything a dsp-ocr node needs on Ubuntu 24.04:
#   Java 21 (headless JRE), Tesseract 5 + English language data, AWS CLI v2.
# Used once by scripts/build-ami.sh (baked into the AMI) and, only as a fallback when no
# pre-baked AMI exists, by the user-data script on every boot.
set -eux
export DEBIAN_FRONTEND=noninteractive
APT="apt-get -y -q -o DPkg::Lock::Timeout=600"
$APT update
$APT install --no-install-recommends openjdk-21-jre-headless tesseract-ocr tesseract-ocr-eng unzip curl ca-certificates

# tess4j loads "libtesseract.so" and "libleptonica.so" through JNA, but Ubuntu ships only versioned
# file names (libtesseract.so.5, and Leptonica as liblept.so.5): add the unversioned links.
LIBDIR=/usr/lib/$(uname -m)-linux-gnu
link_lib() { # link_lib <name> <candidate files...>
  NAME=$1; shift
  [ -e "$LIBDIR/lib$NAME.so" ] && return 0
  TARGET=$(ls "$@" 2>/dev/null | sort -V | tail -n 1 || true)
  if [ -z "$TARGET" ]; then echo "lib$NAME not found"; return 1; fi
  ln -s "$TARGET" "$LIBDIR/lib$NAME.so"
}
link_lib tesseract "$LIBDIR"/libtesseract.so.*
link_lib leptonica "$LIBDIR"/libleptonica.so.* "$LIBDIR"/liblept.so.*

if ! command -v aws >/dev/null 2>&1; then
  curl -sSL "https://awscli.amazonaws.com/awscli-exe-linux-$(uname -m).zip" -o /tmp/awscliv2.zip
  unzip -q -o /tmp/awscliv2.zip -d /tmp
  /tmp/aws/install
  rm -rf /tmp/aws /tmp/awscliv2.zip
fi

java -version
tesseract --version | head -n 1
aws --version

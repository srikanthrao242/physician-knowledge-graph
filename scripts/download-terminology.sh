#!/usr/bin/env bash
# Downloads the freely available code systems into terminology/ (git-ignored) and checks their SHA-256.
# cms.gov blocks requests from outside the US, so the CMS files come from the Internet Archive's
# byte-for-byte captures of the official cms.gov URLs. ICD-10-CM comes straight from the CDC.
# LOINC is not downloaded here: it needs a loinc.org account and license acceptance.
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)/terminology"

download() {
  local dir="$1" file="$2" url="$3" sha256="$4"
  mkdir -p "$ROOT/$dir"
  if [[ ! -f "$ROOT/$dir/$file" ]]; then
    echo "Downloading $dir/$file"
    curl -sSfL -m 600 -o "$ROOT/$dir/$file" "$url"
  fi
  echo "$sha256  $ROOT/$dir/$file" | shasum -a 256 -c -
  unzip -qo "$ROOT/$dir/$file" -d "$ROOT/$dir"
}

# ICD-10-CM FY2027 (effective 2026-10-01 to 2027-09-30): diagnoses
download icd10cm icd10cm-code-descriptions-2027.zip \
  https://ftp.cdc.gov/pub/Health_Statistics/NCHS/Publications/ICD10CM/2027/icd10cm-code-descriptions-2027.zip \
  93e3ad6004badf470c55bfe679b748ae88fd9b2b421851e409eec382c7713b9a

# ICD-10-PCS FY2027: inpatient procedures
download icd10pcs 2027-icd-10-pcs-order-file-long-abbreviated-titles.zip \
  https://web.archive.org/web/20260810141821id_/https://www.cms.gov/files/zip/2027-icd-10-pcs-order-file-long-abbreviated-titles.zip \
  c9064c5c66873ecc4cc9aab1b100be605f2db457fd458113076b5eb6ce246439

# HCPCS Level II, October 2026 quarterly release: outpatient procedures, supplies, services
download hcpcs october-2026-alpha-numeric-hcpcs-file.zip \
  https://web.archive.org/web/20260913055912id_/https://www.cms.gov/files/zip/october-2026-alpha-numeric-hcpcs-file.zip \
  e98e5f006e3f9e90fb48279fa8c3c1e988232703a772d804d650e7216cc53680

# ICD-11 MMS 2026-01, WHO simple tabulation: diagnoses (same release as the local WHO ICD-API container)
download icd11 SimpleTabulation-ICD-11-MMS-en.zip \
  https://icdcdn.who.int/static/releasefiles/2026-01/SimpleTabulation-ICD-11-MMS-en.zip \
  f1356588f40953a83e3af2b662deab47c5e269f944d1ea4ed0cfeb2007c7cd39

# LOINC: downloaded by hand. Only the main table and the license are extracted; the full zip unpacks to about 1 GB.
loinc_zip="$(ls "$ROOT"/loinc/Loinc_*.zip 2>/dev/null | sort | tail -1 || true)"
if [[ -z "$loinc_zip" ]]; then
  echo "LOINC missing: download the LOINC Table File (CSV) from https://loinc.org/downloads/ into $ROOT/loinc/"
else
  unzip -qo "$loinc_zip" 'LoincTable/*' 'LoincLicense_*.txt' -d "$ROOT/loinc"
  echo "LOINC: using $(basename "$loinc_zip")"
fi

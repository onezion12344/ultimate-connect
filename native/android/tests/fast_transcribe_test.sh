#!/bin/bash
# Host-only tests for the fast-transcription pure core.
# Recompiles the segmenter, WAV writer, format/merge logic, verbose_json
# parser, streamed request builders, their HTTP senders (Http, TranscribeHttp,
# the two multipart transcribers), the AAC encoder loop policy and the job
# segment state machine from this tree on every run. No device, no Gradle, no
# android.jar. The only network use is a loopback HttpServer inside the test.
#
# The JVM heap is capped at 96 MB so the 160 MB streaming checks fail with an
# OutOfMemoryError if any body is built in memory.
set -euo pipefail

HERE="$(cd "$(dirname "$0")" && pwd)"
UI="$(dirname "$HERE")"
SRC="$UI/src/ai/onezion/phoneclip"

T=$(mktemp -d)
trap 'rm -rf "$T"' EXIT

if ! javac --release 17 -encoding UTF-8 -d "$T" \
    "$SRC/AudioSegmenter.java" \
    "$SRC/WavWriter.java" \
    "$SRC/TranscriptFormat.java" \
    "$SRC/VerboseJson.java" \
    "$SRC/TranscribeRequest.java" \
    "$SRC/ChunkFile.java" \
    "$SRC/SourcePolicy.java" \
    "$SRC/RetryAfter.java" \
    "$SRC/JobSegments.java" \
    "$SRC/StartLedger.java" \
    "$SRC/AacEncodeLoop.java" \
    "$SRC/Http.java" \
    "$SRC/TranscribeHttp.java" \
    "$SRC/SegmentTranscriber.java" \
    "$SRC/MacRelaySegmentTranscriber.java" \
    "$SRC/TranscriptionsSegmentTranscriber.java" \
    "$HERE/FastTranscribeTest.java"; then
  echo "FAIL  host test did not compile" >&2
  exit 1
fi

java -Xmx96m -Djava.net.useSystemProxies=false \
  -Dft.res="$UI/res/values/strings.xml" -Dft.src="$SRC" \
  -cp "$T" ai.onezion.phoneclip.FastTranscribeTest

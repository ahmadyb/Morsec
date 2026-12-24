#!/usr/bin/env node
/*
 * Slice 4B: test-only real composition. Static boundaries are not runtime,
 * device, TLS, power-loss or security-review evidence. --self-test mutates the
 * guarded inputs in memory and must reject each mutation independently.
 */
import { existsSync, readFileSync, readdirSync } from 'node:fs';
import { join, relative } from 'node:path';

const ROOT = process.cwd();
const SELF = process.argv.includes('--self-test');
const P = {
  build: 'transport-lan/build.gradle.kts',
  composition: 'transport-lan/src/sharedTest/kotlin/app/morsecode/transport/lan/security/Slice4bComposition.kt',
  ports: 'transport-lan/src/sharedTest/kotlin/app/morsecode/transport/lan/security/Slice4bStoragePorts.kt',
  jvm: 'transport-lan/src/test/kotlin/app/morsecode/transport/lan/security/Slice4bCompositionTest.kt',
  api: 'transport-lan/src/androidTest/kotlin/app/morsecode/transport/lan/security/Slice4bCompositionApi23Test.kt',
  pairing: 'transport-lan/src/androidTest/kotlin/app/morsecode/transport/lan/security/Api23PairingSupport.kt',
  manifest: 'transport-lan/src/androidTest/AndroidManifest.xml',
  provider: 'transport-lan/src/androidTest/kotlin/app/morsecode/transport/lan/security/Slice4bTestProvider.kt',
  runtime: 'core-transfer/src/main/kotlin/app/morsecode/core/transfer/runtime/SingleFileRuntime.kt',
  runtimePorts: 'core-transfer/src/main/kotlin/app/morsecode/core/transfer/runtime/SingleFilePorts.kt',
  workflow: '.github/workflows/android-ci.yml',
  script: 'ci/run-api23-instrumentation.sh',
  evidence: 'tools/ci/test_evidence.py',
  fixtures: 'tools/ci/test_test_evidence.py',
  apk: 'tools/ci/verify_storage_apk_boundary.py',
  apkFixtures: 'tools/ci/test_storage_apk_boundary.py',
};
const PROVIDER = 'app.morsecode.transport.lan.security.Slice4bTestProvider';
const AUTHORITY = 'app.morsecode.core.storage.test.slice4b.provider';
const skip = new Set(['.git', '.gradle', '.cache', '.agent-backups', 'node_modules', 'build', 'dist', 'out', 'target', '.next', '.venv', 'ci-logs', '__pycache__', 'Unselected files']);
function walk(dir, out = []) {
  if (!existsSync(dir)) return out;
  for (const entry of readdirSync(dir, { withFileTypes: true })) {
    if (entry.isDirectory()) {
      if (!skip.has(entry.name)) walk(join(dir, entry.name), out);
    } else if (entry.isFile()) out.push(relative(ROOT, join(dir, entry.name)).replaceAll('\\', '/'));
  }
  return out;
}
function collect() { return new Map(walk(ROOT).map(path => [path, readFileSync(join(ROOT, path), 'utf8')])); }
function text(files, path) { return files.get(path) ?? ''; }
// Mask comments but preserve code and quoted text. Nested comments matter in Kotlin.
function noComments(input) {
  let out = '', i = 0, mode = 'code', depth = 0;
  while (i < input.length) {
    const two = input.slice(i, i + 2), three = input.slice(i, i + 3), c = input[i];
    if (mode === 'code') {
      if (two === '//') { out += '  '; i += 2; mode = 'line'; }
      else if (two === '/*') { out += '  '; i += 2; mode = 'block'; depth = 1; }
      else if (three === '"""') { out += three; i += 3; mode = 'triple'; }
      else if (c === '"' || c === "'") { out += c; i++; mode = c; }
      else { out += c; i++; }
    } else if (mode === 'line') {
      if (c === '\n') { out += '\n'; mode = 'code'; } else out += ' ';
      i++;
    } else if (mode === 'block') {
      if (two === '/*') { out += '  '; i += 2; depth++; }
      else if (two === '*/') { out += '  '; i += 2; if (--depth === 0) mode = 'code'; }
      else { out += c === '\n' ? '\n' : ' '; i++; }
    } else if (mode === 'triple') {
      if (three === '"""') { out += three; i += 3; mode = 'code'; }
      else { out += c; i++; }
    } else {
      out += c; i++;
      if (c === '\\' && i < input.length) out += input[i++];
      else if (c === mode) mode = 'code';
    }
  }
  return out;
}
function code(files, path) { return noComments(text(files, path)); }
function ordered(haystack, parts) {
  let offset = 0;
  for (const part of parts) {
    const index = haystack.indexOf(part, offset);
    if (index < 0) return false;
    offset = index + part.length;
  }
  return true;
}
function section(value, from, to) {
  const start = value.indexOf(from), end = value.indexOf(to, start + from.length);
  return start >= 0 && end >= 0 ? value.slice(start, end) : '';
}
function count(value, expression) { return [...value.matchAll(expression)].length; }
function isProduction(path) {
  const source = /(?:^|\/)src\/([^/]+)\//.exec(path);
  return !!source && !['test', 'androidTest'].includes(source[1]) && !path.startsWith('transport-lan/src/sharedTest/');
}
function attr(block, name, value) {
  return new RegExp(`\\bandroid:${name}\\s*=\\s*["']${value.replace(/[.*+?^${}()|[\]\\]/g, '\\$&')}["']`).test(block);
}

function testOnlySourceSets(files) {
  const build = code(files, P.build);
  const shared = [...files.keys()].filter(p => p.startsWith('transport-lan/src/sharedTest/')).sort();
  const expected = [P.composition, P.ports].sort();
  const configs = ['test', 'androidTest'];
  const references = [...build.matchAll(/[^\n]*src\/sharedTest\/kotlin[^\n]*/g)].map(m => m[0].trim());
  const allowed = configs.map(c => `getByName("${c}").java.srcDir("src/sharedTest/kotlin")`);
  const dependencyLines = build.split('\n').filter(line => /project\(\s*["']:core-(?:storage|data)["']\s*\)/.test(line)).map(line => line.trim());
  // The production engine adds exactly one implementation line for storage;
  // data stays test-only. Any other production dependency is a new boundary.
  const expectedDependencies = ['testImplementation', 'androidTestImplementation'].flatMap(c =>
    ['storage', 'data'].map(m => `${c}(project(":core-${m}"))`))
    .concat('implementation(project(":core-storage"))').sort();
  const productionClean = [...files].filter(([p]) => isProduction(p)).every(([, value]) =>
    !/Slice4b|app\.morsecode\.core\.storage\.test\.slice4b\.provider/.test(value));
  return shared.join('\n') === expected.join('\n') && references.sort().join('\n') === allowed.sort().join('\n') &&
    dependencyLines.sort().join('\n') === expectedDependencies.join('\n') && productionClean;
}
function privateProvider(files) {
  const xml = text(files, P.manifest).replace(/<!--[\s\S]*?-->/g, '');
  const providers = [...xml.matchAll(/<provider\b[^>]*\/?\s*>/g)].map(m => m[0]);
  const test = providers.filter(p => attr(p, 'name', PROVIDER) || attr(p, 'authorities', AUTHORITY));
  const elsewhere = [...files].filter(([p, value]) => p !== P.manifest && /AndroidManifest\.xml$/.test(p) &&
    (value.includes(PROVIDER) || value.includes(AUTHORITY)));
  const source = code(files, P.provider), api = code(files, P.api);
  return test.length === 1 && providers.length === 1 && elsewhere.length === 0 &&
    attr(test[0], 'name', PROVIDER) && attr(test[0], 'authorities', AUTHORITY) &&
    ['exported', 'grantUriPermissions', 'multiprocess'].every(a => attr(test[0], a, 'false')) &&
    source.includes('class Slice4bTestProvider : ContentProvider') && source.includes('object Slice4bProviderControls') &&
    source.includes('ParcelFileDescriptor.createReliablePipe()') && source.includes('writer.closeWithError(') &&
    source.includes('ownedDescriptors.forEach') && source.includes('ownedThreads.forEach') &&
    source.includes('directory.deleteRecursively()') && api.includes('resolveContentProvider(') &&
    api.includes('assertEquals(Process.myUid(), provider.applicationInfo.uid)') &&
    api.includes('assertFalse(provider.exported)') && api.includes('assertFalse(provider.grantUriPermissions)');
}
function realClaimAndSingleReader(files) {
  const body = code(files, P.composition);
  const claim = body.slice(body.indexOf('fun claim('));
  const receive = section(body, 'fun receiveNext(', 'private inline fun runtimeEntry(');
  const stop = section(body, 'private fun requestStop(', 'override fun toString()');
  return ordered(claim, [
    'recipientId != null', 'descriptor.expectedSha256 == null', 'descriptor.isFolderArchive',
    'descriptor.protocolVersion != ProtocolVersion.CURRENT', 'descriptor.chunkSize.value != CHUNK_BYTES',
    'authority.claim()', 'claimed.payload', 'claimed.recordLayer.sessionId != keys.sessionId',
    'keys.claimRecordLayer()', 'LanMultiplexedRecordChannel(', 'SingleFileRuntime(',
    'MonotonicSocketDeadline(', 'deadline.arm { owner.requestStop(',
  ]) && count(claim, /claimRecordLayer\s*\(/g) === 1 &&
    !/\b(?:SecureRecordLayer|LanPayloadRecordLayer)\s*\(/.test(claim) &&
    ordered(receive, ['busy.compareAndSet(false, true)', 'mux.receiveNext(', 'runtime.receive(received.frame)', 'received.frame.payload.fill(0)']) &&
    receive.includes('onControl(received.record)') && receive.includes('received.record.clearSensitive()') &&
    receive.includes('result is SingleFileResult.Refused') && receive.includes('SessionFailureCode.SECURE_SESSION_RECORD_INVALID') &&
    ordered(stop, ['stopping.compareAndSet(false, true)', 'deadline.complete()', 'mux.close()', 'source?.close()',
      'if (!busy.get()) finishTeardown()', 'runtime.cancel()', 'destination?.close()', 'capability.close()', 'authority.close()']) &&
    body.includes('snapshot?.state == TransferState.FAILED_RETRYABLE') &&
    body.includes('type == SecureRecordType.SESSION_CLOSE') &&
    !/\b(?:GlobalScope|Thread|Executors)\b/.test(body);
}
function typedFrames(files) {
  const body = code(files, P.runtime), ports = code(files, P.runtimePorts);
  const receive = section(body, 'public fun receive(', 'public fun cancel(');
  return ports.includes('public fun send(frame: TransferFrame): PortResult<Unit>') &&
    ordered(receive, ['incoming.copy(payload = incoming.payload.copyOf())', 'if (!frame.payloadIsIntact())',
      'frame.sessionId != snapshot.sessionId', 'frame.recipientId != snapshot.recipientId',
      'validEnvelopePosition(frame)', 'FramePayloads.parse(frame)']) &&
    body.includes('port { transport.send(frame) }') && !body.includes('transport.send(FrameCodec.encode(');
}
function realStorageAndBarriers(files) {
  const body = code(files, P.ports);
  const factory = section(body, 'fun createFresh(', 'internal fun interface Slice4bDestinationFactory');
  const write = section(body, 'override fun writeDurably(', 'fun checkpointStarting()');
  const verify = section(body, 'override fun openVerification()', 'override fun close()');
  const commit = section(body, 'override fun commitVerified()', 'override fun close()');
  const transition = section(body, 'override fun saveTransition(', 'override fun saveCheckpoint(');
  const checkpoint = section(body, 'override fun saveCheckpoint(', 'override fun toString()');
  const cleanup = section(body, 'override fun close() {\n        if (!closed.compareAndSet(false, true)) return\n        val target', 'internal class Slice4bSnapshotPort');
  return body.includes('TypedSourceReader.openAt(source, 0L)') && body.includes('SourceChangePolicy.evaluate(original, current)') &&
    !/\bSourceHandle\b|source\.openAt\s*\(/.test(body) &&
    ordered(factory, ['file.createNewFile()', 'store.open(identity)', 'target.verificationSource()',
      'DestinationSession.open(', 'sink = target', 'verificationSource = source']) &&
    body.includes('synchronized(ownershipLock)') && body.includes('dispose = opened') &&
    body.includes('abandoned.session.abort()') && body.includes('abandoned.session.close()') &&
    write.includes('target.writeAt(offset, bytes)') &&
    write.includes('FlushDurability.DurableFlushSupported -> PortResult.Success(Unit)') &&
    /FlushDurability\.FlushAttemptedGuaranteeUnknown\s*,\s*FlushDurability\.FlushUnsupported\s*,\s*is\s+FlushDurability\.FlushFailed\s*->\s*PortResult\.Failed\(destinationFailure\(\)\)/.test(write) &&
    verify.includes('target.expectedFrontier != totalBytes || target.confirmedFrontier != totalBytes') &&
    verify.includes('verificationSource ?:') &&
    ordered(commit, ['target.verify(expected,', 'checked.bytes != totalBytes', 'checked.digest != expected',
      'commitAttempted = true', 'target.commit()']) &&
    transition.includes('if (result is StoreResult.Ok) PortResult.Success(Unit) else PortResult.Indeterminate') &&
    ordered(checkpoint, ['destination?.checkpointStarting()', 'store.saveCheckpoint(transferId, offset)',
      'if (result !is StoreResult.Ok) return PortResult.Indeterminate',
      'destination.acceptDurableCheckpoint(offset.value)', 'lease.live()']) &&
    cleanup.includes('!commitAttempted && !checkpointMayHavePersisted && target.confirmedFrontier == 0L') &&
    cleanup.includes('target.abort()') && cleanup.includes('target.close()');
}
function testsArePresent(files) {
  const jvm = code(files, P.jvm), api = code(files, P.api), pairing = code(files, P.pairing);
  const jvmClass = section(jvm, '@RunWith(RobolectricTestRunner::class)', 'class Slice4bCompositionTest {');
  const apiAck = section(api, 'onOutboundType = { type ->', '\n            )');
  const testCount = value => count(value, /@Test(?:\([^\n]*\))?\s*\n\s*fun\s+/g);
  const jvmMethods = ['boundarySizesUseRealPakeAuthorityMuxRuntimeAndPrivateFile',
    'authenticatedFramesForAnotherTransferOrRecipientCannotReachStorage',
    'existingPartialCannotBeAdoptedOrDeletedByAFreshSession',
    'checkpointExceptionAfterCommitRetainsPartialWithoutSendingAck',
    'typedCheckpointFailureAfterCommitRemainsUnknownAndNeverAcknowledges',
    'typedFailureAfterPublishedCompletionRemainsUnknownAndNeverSendsSuccess',
    'verifiedPartialChangedBeforeCommitCannotBePublished',
    'expiryDuringSuccessfulCheckpointKeepsThePersistedPartialAndSendsNoAck',
    'cancellationWhileDestinationOpenIsInFlightDisposesTheLateSession',
    'scheduledExpiryInterruptsAnAlreadyBlockedSocketReadAndClosesOnce',
    'concurrentClosesDuringCommittedCheckpointRetainPartialAndNeverAcknowledge',
    'scheduledExpiryInterruptsAnInFlightWriteAndClosesTheUnderlyingSocketOnce',
    'sessionCloseAndTimeoutEndTheWholeOwner'];
  const apiMethods = ['privateFilesOfEveryBoundarySizeCrossRealTlsMuxRuntimeStorageAndReopenRoom',
    'safSourceAndInterleavedControlUseTheSameAuthenticatedReceiveOwner',
    'peerLossAfterOneAcknowledgementRetainsTheReopenedRoomCheckpointAndPartial',
    'authenticatedExpiryStopsAtTheReopenedLastConfirmedBoundary',
    'authenticatedCorruptChunkFailsCrcBeforeDestinationWriteOrAcknowledgement',
    'failedCommitLeavesProvisionalRoomStateAndNeverEmitsSuccess',
    'safProviderPrematureEofStopsWithoutCheckpointOrPublication'];
  return testCount(jvm) >= 23 && testCount(api) >= 9 &&
    jvmMethods.every(name => jvm.includes(`fun ${name}(`)) && apiMethods.every(name => api.includes(`fun ${name}(`)) &&
    jvmClass.includes('@ConscryptMode(ConscryptMode.Mode.OFF)') &&
    jvm.includes('runPairing(') && jvm.includes('SocketPairingExchangeIo(') && jvm.includes('SocketPairingRecordIo(') &&
    jvm.includes('PayloadTransferGate.evaluate(') && api.includes('AndroidJUnit4::class') &&
    api.includes('assertEquals(23, Build.VERSION.SDK_INT)') && api.includes('Room.databaseBuilder(') &&
    api.includes('DataModule.provideTransferSnapshotStore(') && api.includes('SafDocumentTransferSources.create(') &&
    api.includes('"TLSv1.3"') && api.includes('reopenReceiver()') &&
    ordered(apiAck, ['if (type == FrameType.CHUNK_ACK)', 'receiverStore.loadTransfer(transferId)',
      'assertTrue(confirmed > 0L)', 'assertEquals(confirmed, partialStore.fileFor(identity).length())', 'receiverFrames += type']) &&
    count(pairing, /SecureLanPairingCoordinator\s*\(/g) === 2 && !api.includes('RobolectricTestRunner');
}
function ciEvidence(files) {
  const workflow = text(files, P.workflow), script = text(files, P.script), evidence = text(files, P.evidence);
  const apk = text(files, P.apk), fixtures = text(files, P.fixtures), apkFixtures = text(files, P.apkFixtures);
  const branch = /elif \[ "\$script" = tools\/verify\/slice4b-test-boundary\.mjs \]; then([\s\S]*?)\n\s*else/.exec(workflow)?.[1] ?? '';
  const observations = [
    'private_real_tls_runtime_mux_room boundary_sizes=ok reopen_length_digest=ok',
    'saf_source real_resolver typed_reader interleaved_control=ok',
    'peer_loss room_reopen_last_confirmed=ok unpublished_partial=retained',
    'expiry room_reopen_last_confirmed=ok no_late_ack=ok',
    'authenticated_corrupt_chunk crc_before_write_ack=ok',
    'commit_failure room_reopen_provisional no_success=ok',
  ];
  return /for script in [^\n]*tools\/verify\/slice4b-test-boundary\.mjs/.test(workflow) &&
    branch.includes('node "$script" --self-test || echo "VERIFIER FAILED: $script"') &&
    branch.includes('node "$script" || echo "VERIFIER FAILED: $script"') &&
    workflow.includes('grep -q "VERIFIER FAILED" ci-logs/15-verifiers.log && exit 1') &&
    script.includes('adb logcat -v time -s "$COMPOSITION_TAG:I" >> ci-logs/64-api23-composition-observations.log') &&
    script.includes('kill "$COMPOSITION_LOGCAT_PID"') && script.includes('wait "$COMPOSITION_LOGCAT_PID"') &&
    script.includes(':transport-lan:connectedDebugAndroidTest') && script.includes('exit "$status"') &&
    evidence.includes('for marker in API23_COMPOSITION_MARKERS:') && evidence.includes('I/Morsec4B') &&
    evidence.includes('Slice4bCompositionApi23Test"): 9') && evidence.includes('Slice4bCompositionTest"): 23') &&
    observations.every(marker => evidence.includes(marker) && text(files, P.api).includes(marker)) &&
    fixtures.includes('test_api23_requires_each_tagged_composition_observation') &&
    apk.includes('transport-lan/build/outputs/apk/androidTest/debug/*.apk') &&
    apk.includes('COMPOSITION_PROVIDER') && apk.includes('COMPOSITION_AUTHORITY') &&
    apk.includes('b"Slice4bComposition"') && apk.includes('b"Slice4b"') &&
    apkFixtures.includes('test_composition_provider_and_test_only_code_are_required_and_isolated');
}
const rules = [
  ['only two shared test sources; production depends on storage only through the engine', testOnlySourceSets],
  ['test provider is private, same-UID, bounded and cleaned up', privateProvider],
  ['one real authority claim, typed mux reader, deadline and whole-owner teardown', realClaimAndSingleReader],
  ['typed runtime copies and validates every frame before parsing', typedFrames],
  ['typed storage, same-partial verification and durable checkpoint barriers', realStorageAndBarriers],
  ['JVM and real API-23 composition and fault scenarios are present', testsArePresent],
  ['CI mutation-tests the boundary and requires device, source and APK evidence', ciEvidence],
];
function mutate(files, path, before, after) {
  const original = text(files, path);
  if (!original.includes(before)) throw new Error(`missing mutation target ${path}: ${before}`);
  const copy = new Map(files); copy.set(path, original.replace(before, after)); return copy;
}
function add(files, path, value) { const copy = new Map(files); copy.set(path, value); return copy; }
function selfTest(files) {
  const cases = [
    ['production imports shared test sources', testOnlySourceSets, () => mutate(files, P.build, 'getByName("test").java.srcDir', 'getByName("main").java.srcDir')],
    ['production directly depends on storage', testOnlySourceSets, () => mutate(files, P.build, 'testImplementation(project(":core-storage"))', 'implementation(project(":core-storage"))')],
    ['production directly depends on data', testOnlySourceSets, () => mutate(files, P.build, 'testImplementation(project(":core-data"))', 'implementation(project(":core-data"))')],
    ['unreviewed shared source added', testOnlySourceSets, () => add(files, 'transport-lan/src/sharedTest/kotlin/Fake.kt', 'class Fake')],
    ['test composition imported by production', testOnlySourceSets, () => add(files, 'app/src/main/kotlin/Leak.kt', 'val x = Slice4bComposition()')],
    ['test provider exported', privateProvider, () => mutate(files, P.manifest, 'android:exported="false"', 'android:exported="true"')],
    ['test provider grants URIs', privateProvider, () => mutate(files, P.manifest, 'android:grantUriPermissions="false"', 'android:grantUriPermissions="true"')],
    ['test provider is multiprocess', privateProvider, () => mutate(files, P.manifest, 'android:multiprocess="false"', 'android:multiprocess="true"')],
    ['provider installed in production manifest', privateProvider, () => add(files, 'app/src/main/AndroidManifest.xml', `<provider android:name="${PROVIDER}"/>`)],
    ['provider cleanup omitted', privateProvider, () => mutate(files, P.provider, 'ownedDescriptors.forEach', 'unusedDescriptors.forEach')],
    ['same UID assertion removed', privateProvider, () => mutate(files, P.api, 'assertEquals(Process.myUid(), provider.applicationInfo.uid)', 'Unit')],
    ['non-null recipient accepted', realClaimAndSingleReader, () => mutate(files, P.composition, 'recipientId != null', 'false')],
    ['digest requirement removed', realClaimAndSingleReader, () => mutate(files, P.composition, 'descriptor.expectedSha256 == null', 'false')],
    ['real authority claim removed', realClaimAndSingleReader, () => mutate(files, P.composition, 'authority.claim()', 'fakeAuthority()')],
    ['single-use payload claim bypassed', realClaimAndSingleReader, () => mutate(files, P.composition, 'keys.claimRecordLayer()', 'fakePayloadLayer()')],
    ['session binding removed', realClaimAndSingleReader, () => mutate(files, P.composition, 'claimed.recordLayer.sessionId != keys.sessionId', 'false')],
    ['one receive owner removed', realClaimAndSingleReader, () => mutate(files, P.composition, 'mux.receiveNext(deadlineElapsedMillis)', 'fakeReceive()')],
    ['consumed frame refusal ignored', realClaimAndSingleReader, () => mutate(files, P.composition, 'if (result is SingleFileResult.Refused) requestStop(SessionFailureCode.SECURE_SESSION_RECORD_INVALID)', 'Unit')],
    ['deadline is not armed', realClaimAndSingleReader, () => mutate(files, P.composition, 'deadline.arm { owner.requestStop(', 'fakeArm { owner.requestStop(')],
    ['whole socket is not closed', realClaimAndSingleReader, () => mutate(files, P.composition, '            mux.close()\n            source?.close()', '            source?.close()')],
    ['authority teardown omitted', realClaimAndSingleReader, () => mutate(files, P.composition, 'runCatching { authority.close() }\n    }', 'runCatching { Unit }\n    }')],
    ['runtime accepts mutable caller frame', typedFrames, () => mutate(files, P.runtime, 'incoming.copy(payload = incoming.payload.copyOf())', 'incoming')],
    ['runtime skips frame checksum', typedFrames, () => mutate(files, P.runtime, 'if (!frame.payloadIsIntact())', 'if (false)')],
    ['runtime skips recipient binding', typedFrames, () => mutate(files, P.runtime, 'frame.recipientId != snapshot.recipientId', 'false')],
    ['source bypasses typed reader', realStorageAndBarriers, () => mutate(files, P.ports, 'TypedSourceReader.openAt(source, 0L)', 'source.openAt(0L)')],
    ['existing partial can be adopted', realStorageAndBarriers, () => mutate(files, P.ports, 'file.createNewFile()', 'true')],
    ['verification reads another source', realStorageAndBarriers, () => mutate(files, P.ports, 'verificationSource = source', 'verificationSource = unrelated')],
    ['late open is not disposed', realStorageAndBarriers, () => mutate(files, P.ports, 'abandoned.session.close()', 'Unit')],
    ['unknown provider flush becomes a durable success', realStorageAndBarriers, () => mutate(files, P.ports, 'FlushDurability.FlushAttemptedGuaranteeUnknown, FlushDurability.FlushUnsupported,', 'FlushDurability.FlushAttemptedGuaranteeUnknown -> PortResult.Success(Unit)\n                FlushDurability.FlushUnsupported,')],
    ['checkpoint ambiguity marker removed', realStorageAndBarriers, () => mutate(files, P.ports, 'destination?.checkpointStarting()', 'Unit')],
    ['typed checkpoint failure guessed definite', realStorageAndBarriers, () => mutate(files, P.ports, 'if (result !is StoreResult.Ok) return PortResult.Indeterminate', 'if (result !is StoreResult.Ok) return PortResult.Failed(persistenceFailure())')],
    ['typed transition failure guessed definite', realStorageAndBarriers, () => mutate(files, P.ports, 'if (result is StoreResult.Ok) PortResult.Success(Unit) else PortResult.Indeterminate', 'if (result is StoreResult.Ok) PortResult.Success(Unit) else PortResult.Failed(persistenceFailure())')],
    ['checkpoint result no longer promoted', realStorageAndBarriers, () => mutate(files, P.ports, 'destination.acceptDurableCheckpoint(offset.value)', 'true')],
    ['confirmed partial may be deleted after ambiguity', realStorageAndBarriers, () => mutate(files, P.ports, '!commitAttempted && !checkpointMayHavePersisted && target.confirmedFrontier == 0L', '!commitAttempted && target.confirmedFrontier == 0L')],
    ['destination is published without re-verification', realStorageAndBarriers, () => mutate(files, P.ports, 'target.verify(expected,', 'fakeVerify(expected,')],
    ['Android Conscrypt enabled in host-only test', testsArePresent, () => mutate(files, P.jvm, '@ConscryptMode(ConscryptMode.Mode.OFF)', '@ConscryptMode(ConscryptMode.Mode.ON)')],
    ['in-flight write expiry test removed', testsArePresent, () => mutate(files, P.jvm, 'fun scheduledExpiryInterruptsAnInFlightWriteAndClosesTheUnderlyingSocketOnce(', 'fun other(')],
    ['blocked socket read expiry test removed', testsArePresent, () => mutate(files, P.jvm, 'fun scheduledExpiryInterruptsAnAlreadyBlockedSocketReadAndClosesOnce(', 'fun other(')],
    ['concurrent checkpoint close test removed', testsArePresent, () => mutate(files, P.jvm, 'fun concurrentClosesDuringCommittedCheckpointRetainPartialAndNeverAcknowledge(', 'fun other(')],
    ['real TLS device pairing removed', testsArePresent, () => mutate(files, P.pairing, 'SecureLanPairingCoordinator(', 'FakePairing(')],
    ['device Room construction removed', testsArePresent, () => mutate(files, P.api, 'Room.databaseBuilder(', 'fakeRoom(')],
    ['device ACK checkpoint assertion bypassed', testsArePresent, () => mutate(files, P.api, 'if (type == FrameType.CHUNK_ACK)', 'if (false)')],
    ['composition markers ignored', ciEvidence, () => mutate(files, P.evidence, 'for marker in API23_COMPOSITION_MARKERS:', 'for marker in ():')],
    ['composition stream omitted', ciEvidence, () => mutate(files, P.script, 'adb logcat -v time -s "$COMPOSITION_TAG:I" >> ci-logs/64-api23-composition-observations.log', 'true')],
    ['device suite floor removed', ciEvidence, () => mutate(files, P.evidence, 'Slice4bCompositionApi23Test"): 9', 'Slice4bCompositionApi23Test"): 0')],
    ['composition APK inspection omitted', ciEvidence, () => mutate(files, P.apk, 'transport-lan/build/outputs/apk/androidTest/debug/*.apk', 'missing/*.apk')],
    ['composition guard mutation run omitted', ciEvidence, () => mutate(files, P.workflow, 'elif [ "$script" = tools/verify/slice4b-test-boundary.mjs ]; then', 'elif [ "$script" = tools/verify/other.mjs ]; then')],
  ];
  let failures = 0;
  for (const [name, rule, change] of cases) {
    let caught = false;
    try { caught = rule(files) && !rule(change()); } catch (error) { console.error(`  ERROR ${name}: ${error.message}`); }
    console.log(`  ${caught ? 'PASS' : 'FAIL'}  mutation: ${name}`);
    if (!caught) failures++;
  }
  console.log(`\n${cases.length - failures}/${cases.length} mutations caught, ${failures} failed`);
  return failures;
}
const files = collect();
let failures = 0;
console.log('Slice 4B test-only composition boundary');
for (const [name, rule] of rules) {
  let ok = false;
  try { ok = rule(files); } catch (error) { console.error(`  ERROR ${name}: ${error.message}`); }
  console.log(`  ${ok ? 'PASS' : 'FAIL'}  ${name}`);
  if (!ok) failures++;
}
console.log(`\n${rules.length - failures}/${rules.length} checks passed, ${failures} failed`);
if (SELF) failures += selfTest(files);
if (failures) process.exit(1);

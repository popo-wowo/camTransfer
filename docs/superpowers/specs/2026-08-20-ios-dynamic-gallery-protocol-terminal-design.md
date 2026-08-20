# iOS Dynamic Gallery Protocol: Terminal Design

## Status and authority

This document is the implementation authority for iOS wireless Gallery
capability discovery, catalog identity, thumbnail, preview, and original-file
access. All later implementation and review work in these areas must conform
to this document.

It supersedes the protocol-selection, D621 identity, object-access, and HEIF
membership assumptions in
`2026-07-13-ios-camera-filter-download-final-solution.md`. The older document's
single-session, single-command-lane, single-catalog-owner, generation, and
structured-concurrency requirements remain in force unless this document
explicitly replaces them.

This is a terminal architecture target, not a statement that the current
branch or installed application already implements it.

## Executive decision

The production design is one Gallery architecture with a session-scoped,
camera-derived protocol plan. It is not an X-T5 path plus an X-M5 fallback,
and it is not a collection of model-name conditionals.

The required data flow is:

```text
physical camera session
  -> collect declared and negotiated camera facts
  -> resolve one immutable GalleryProtocolPlan for that session
  -> establish the plan's Gallery bootstrap and catalog context
  -> obtain camera-confirmed catalog membership
  -> represent every catalog member as an opaque CameraMediaReference
  -> execute thumbnail, preview, metadata, and original download through
     the object-access contract carried by that same plan
```

`D621` is a catalog result inside a selected protocol plan. It is not a probe
used to choose a plan, and its values must not be assumed to be standard PTP
ObjectHandles.

## Review verdict

The proposed direction is approved with one mandatory correction: dynamic
adaptation cannot be reduced either to model branching or to the assumption
that the camera returns one complete high-level capability manifest. The
terminal design must combine explicit camera declarations, negotiated session
facts, and evidence-backed protocol-adapter knowledge, while preserving the
proven runtime ownership architecture.

The retained architecture is sound: one session owner, one command lane, one
Catalog owner, generation fencing, immutable snapshots, and typed failure
boundaries. The rejected portion is the current protocol interpretation:
local membership heuristics, failure-driven operation probing as plan
selection, and treating a D621 integer as a complete media identity.

This review therefore approves an evolutionary architecture cut rather than a
rewrite. Runtime ownership remains intact; the capability, Catalog-context,
media-identity, and object-access boundaries are replaced behind it.

## Evidence review

### What XApp proves

The checked-in XApp reverse-engineering archive proves the following WLAN
design boundaries:

1. `ImportImageModel.getSearchModeDescAll()` calls
   `CameraConnectWrapper.getSearchModeDescAll(7000)` and stores the returned
   `DevicePropDescAllInfo`.
2. XApp builds the available filter UI from the returned property descriptors.
   For object format `D604`, it checks the returned maximum-value bitmask before
   exposing JPG, HEIF, RAW, or movie choices.
3. WLAN catalog acquisition uses the current SearchMode plus
   `getSpecifiedObjectCountGroupByDate`, `getSpecifiedObjectCount`, and
   `getSpecifiedObjectHandles`.
4. The Java/Kotlin layer stores the returned D621 values as image entries and
   passes each value back to Native as `imageIndex` through
   `ControlFFIR.ReadImageInfo`, `ReadThumbnail`, and `ReadImage`.
5. The Java/Kotlin layer does not construct raw standard-PTP
   `GetObjectInfo/GetThumb/GetPartialObject` requests from a naked D621 value.
   The mapping and command context are owned by `libFFIR.so`.

The relevant local evidence is:

- `.analysis/xapp/jadx/sources/com/fujifilm/xapp/model/importimage/ImportImageModel.java`
- `.analysis/xapp/jadx/sources/com/fujifilm/xapp/common/CameraConnectWrapper.java`
- `.analysis/xapp/jadx/sources/com/fujifilm/xapp/common/ffir/ControlFFIR.java`
- `.analysis/xapp/native/lib/arm64-v8a/libFFIR.so`
- `.analysis/xapp/native/lib/arm64-v8a/libFTLPTPIP.so`

### What XApp does not yet prove

Current evidence does not prove that the camera publishes one complete,
self-describing manifest that directly states all of the following:

- the semantic type of every D621 value;
- the complete thumbnail command sequence;
- the complete preview command sequence;
- the complete original-download command sequence;
- every required state transition for every camera and firmware.

XApp dynamically reads explicit filter/property capabilities, but part of the
protocol contract is hidden in Fujifilm's Native libraries. That Native layer
may combine camera-returned descriptors, negotiated function versions,
connection mode, and protocol-family knowledge. Until reverse engineering or
wire evidence proves the exact source, the iOS implementation must not claim
that a particular behavior was explicitly declared by the camera.

This distinction is mandatory:

```text
explicit camera declaration != negotiated session fact != adapter knowledge
```

All three may contribute to a plan, but their provenance must be recorded.

### What the latest X-M5 log proves

The latest device log proves an upstream identity/context defect rather than a
UIKit decoding defect:

- JPG query: D620/D621 returns 711 values, including `0x442` and `0x441`.
- HEIF is locally inferred with `subtractBaseline`, producing 873 values after
  `ALL=1583` and `format=2456`.
- standard `ObjectInfo (0x1008)` for published JPG/HEIF values returns
  `0x200F`.
- standard `GetThumb (0x100A)` returns `0x2010` and no thumbnail data.
- standard `GetPartialObject (0x101B)` returns `0x200F` for 12 MiB, 4 MiB,
  and 1 MiB requests.
- continuing to issue object reads after identity access has already been
  rejected eventually contributes to transport failure.

Therefore the current implementation has not established that the D621 values
it publishes are valid direct operands for those standard PTP operations.

## Architecture review of the current iOS design

### Retain: lifecycle and concurrency architecture

The following existing direction is stronger and more explicit than XApp's
visible Java/Kotlin layer and must be retained:

- one `CameraSessionRuntime` per physical session;
- one physical PTP session and monotonically increasing transaction lane;
- one serialized `CommandLane`;
- one `CameraGalleryCatalogRuntime` as Catalog lifecycle owner;
- generation-scoped catalog, thumbnail, metadata, preview, and download work;
- immutable presentation snapshots;
- stale-result rejection;
- object failure separated from proven transport loss;
- no UIKit-owned transport or Catalog mutation.

### Replace: local membership and capability heuristics

The following current constructs are not terminal protocol negotiation:

- `CameraVendorCatalogMembershipPolicy.direct`;
- `countSweepThenApply` as a production selection mechanism;
- `subtractBaseline` as a production membership mechanism;
- `CameraVendorCatalogHandleSource.standardList`;
- object-operation `supported/rejected` state learned primarily by sending a
  request to a published object;
- source comments that describe D621 values as standard handles without a
  proven contract.

`subtractBaseline` is specifically forbidden in production. The observed
`ALL=1583`, `format=2456`, `isolated=873` result proves that locally subtracting
two directories from different or misunderstood camera contexts is not a
valid membership contract.

Object-operation failures may still be recorded for diagnostics and error
classification, but they must not be the normal mechanism that chooses the
session's protocol plan.

## Terminal domain model

### GalleryCapabilityFacts

`GalleryCapabilityFacts` is the immutable input to plan resolution. Every fact
must include a provenance:

```swift
enum CapabilityProvenance {
  case cameraDeclared
  case sessionNegotiated
  case protocolAdapter
  case experimentalEvidence
}
```

Required fact groups include:

- physical session identity;
- transport and application mode;
- DeviceInfo supported operations and properties;
- SearchMode descriptor list returned by the camera;
- `D604` supported format mask and data type;
- negotiated function-mode/function-version results;
- card-slot and media state;
- Gallery bootstrap/event facts such as required D212/D22B boundaries;
- catalog API availability and returned data shapes;
- protocol-family/adapter identity with its evidence source.

Model name and firmware may be retained as diagnostic facts. They must not be
the primary production branch key when camera-returned or negotiated facts can
resolve the behavior.

### GalleryProtocolPlan

The resolver produces exactly one immutable plan for one physical session:

```swift
struct GalleryProtocolPlan {
  let capabilitySnapshotID: UUID
  let bootstrapContract: GalleryBootstrapContract
  let searchContract: GallerySearchContract
  let catalogContract: GalleryCatalogContract
  let objectIdentityContract: GalleryObjectIdentityContract
  let metadataContract: GalleryMetadataContract
  let thumbnailContract: GalleryThumbnailContract
  let previewContract: GalleryPreviewContract
  let originalContract: GalleryOriginalContract
}
```

The plan is resolved before production Catalog traffic is exposed to the UI.
It is stable for the physical session. Format/date changes create new Catalog
generations under the same plan; they do not re-negotiate the protocol based on
individual object failures.

If the available facts cannot resolve a safe plan, Gallery remains
`unsupportedProtocol` or `capabilityUnresolved`. The implementation must not
guess a route and publish its results as normal media.

### CameraCatalogContext

Every successful Catalog transaction returns both membership and the context
needed to access those members:

```swift
struct CameraCatalogContext {
  let physicalSessionID: UUID
  let generation: CameraGalleryCatalogGeneration
  let capabilitySnapshotID: UUID
  let searchModeSnapshot: GallerySearchModeSnapshot
  let catalogActivation: GalleryCatalogActivation
  let objectIdentityContract: GalleryObjectIdentityContract
}
```

The context is immutable and generation-scoped. It cannot be reconstructed
later from a naked integer handle.

### CameraMediaReference

Catalog items must stop using an unqualified `UInt32` as their complete
identity:

```swift
struct CameraMediaReference {
  let catalogContext: CameraCatalogContextIdentity
  let vendorKey: UInt32
  let ordinal: Int?
  let declaredFormat: CameraDeclaredMediaFormat?
  let accessContract: GalleryObjectAccessContractID
}
```

`vendorKey` is opaque unless the selected plan explicitly proves it is a
standard PTP ObjectHandle. Naming must not imply more than the evidence.

Thumbnail, preview, metadata, and original download accept a
`CameraMediaReference`, never a naked Catalog integer.

## Capability discovery and plan resolution

### Discovery order

The single session owner performs discovery in this order on the single
command lane:

1. open and initialize the physical PTP session;
2. read standard DeviceInfo operations/properties;
3. negotiate Fujifilm function mode/version where supported;
4. obtain SearchMode/property descriptors from the camera;
5. establish card-slot/media and Gallery bootstrap state;
6. collect protocol-family facts exposed by the connection/handshake;
7. resolve the immutable plan;
8. execute the plan's initial unfiltered Catalog activation;
9. install generation 1 and only then publish `GalleryReady`.

Discovery commands must be protocol-defined capability/negotiation commands.
Arbitrary thumbnail or download attempts against candidate objects are not
capability discovery.

### Resolver rules

The resolver must be deterministic and testable:

```text
same normalized facts -> same plan
```

It may select only an object-access contract backed by one of:

1. explicit camera declaration;
2. negotiated function/protocol version with documented adapter semantics;
3. wire/native evidence promoted into a typed protocol adapter.

Experimental observations cannot silently become production plan rules. They
must first be documented, tested, and promoted with an evidence identifier.

Model-specific compatibility entries are allowed only as a last-resort,
explicitly documented protocol-adapter fact when the camera exposes no usable
discriminator and wire evidence proves the behavior. Such entries are not the
default architecture and require their own regression matrix.

## Catalog contract

### Membership truth

Catalog membership comes from the camera-defined Catalog transaction selected
by the plan. Validation requires:

- declared count equals decoded entry count;
- date-group totals equal entry count;
- uniqueness rules defined by the selected contract;
- camera order is preserved;
- the complete requested SearchMode is bound to the generation;
- required activation/drain/state transitions completed;
- the returned Catalog context is retained with every member.

ObjectInfo, filename, thumbnail content, and failed downloads must not locally
add, remove, or infer Catalog membership.

### Search capability

The UI exposes only filter dimensions and values returned by the camera's
SearchMode descriptors and accepted by the selected adapter. Constants such as
`D604=1/2/4/8/16` may encode known protocol values, but the available values
must come from the current camera's descriptor mask.

An accepted `0x9051 -> 0x2001` proves only that the write was accepted. It does
not by itself prove that the returned Catalog has the requested semantics.
Semantic validity is defined by the selected catalog contract and its required
state transitions, not by local count heuristics.

## Object-access contract

The selected plan owns the mapping from `CameraMediaReference` to concrete
wire operations.

```swift
protocol GalleryObjectAccess {
  func readMetadata(_ reference: CameraMediaReference) async throws
    -> CameraMediaMetadata
  func readThumbnail(_ reference: CameraMediaReference) async throws
    -> CameraThumbnailPayload
  func readPreview(_ reference: CameraMediaReference) async throws
    -> CameraPreviewPayload
  func readOriginal(_ reference: CameraMediaReference, to target: URL)
    async throws -> CameraOriginalTransferResult
}
```

The implementation must preserve the Catalog context while executing these
methods. It must not globally translate every `vendorKey` into a raw parameter
for `0x1008`, `0x100A`, or `0x101B`.

A protocol adapter may use those standard operation codes when its contract
proves they are correct. This does not make the complete Gallery protocol a
generic standard-PTP path.

The exact X-M5 mapping remains an evidence gap. Before implementing an X-M5
adapter, reverse engineering/wire comparison must establish whether Native
XApp uses:

- D621 value directly with additional active Catalog state;
- ordinal-to-handle mapping;
- a vendor metadata/thumbnail/read API;
- an additional current-object or transfer-mode command;
- another contract not yet identified.

No one of these candidates may be selected by guesswork.

## Thumbnail, preview, and original download

These are three independent operations but share the same media identity and
plan:

```text
CameraMediaReference + GalleryProtocolPlan
  -> thumbnail contract
  -> preview contract
  -> original contract
```

They must not maintain independent handle interpretations or re-run plan
selection.

An individual media failure is returned as an object-operation failure unless
socket/session evidence independently proves transport loss. Error handling
must not hide the upstream identity defect, but a rejected object operation
must also not automatically destroy a healthy session.

## State and ownership invariants

The following are non-negotiable:

1. one App-level `CameraSessionRuntime` owns the physical session;
2. one serialized command lane carries bootstrap, discovery, Catalog,
   thumbnail, preview, metadata, and download operations;
3. one `CameraGalleryCatalogRuntime` owns generations and publication;
4. capability facts and the resolved plan are session-scoped and immutable;
5. Catalog context is generation-scoped and immutable;
6. every object operation carries a current `CameraMediaReference`;
7. stale generation work cannot issue new PTP commands or publish results;
8. UI code never selects protocol adapters;
9. transport/vendor code never publishes Gallery state;
10. no second session is created to work around an unresolved object contract.

## Implementation phases and gates

### Phase 0: freeze invalid production heuristics

- mark `subtractBaseline` and count-sweep membership as experiment-only;
- stop describing D621 results as `standardList`;
- prevent new production code from accepting a naked Catalog handle as a
  complete object-access identity;
- retain diagnostics needed to compare current behavior.

This phase must not claim X-M5 functionality is fixed.

### Phase 1: typed capability and identity foundation

- add `GalleryCapabilityFacts` with provenance;
- add deterministic `GalleryProtocolPlanResolver`;
- add `CameraCatalogContext` and `CameraMediaReference`;
- adapt repository/runtime/UI models without changing proven X-T5 wire
  behavior;
- keep the current adapter as a named, evidence-bounded protocol adapter rather
  than calling it standard.

### Phase 2: XApp Native/WLAN contract recovery

- recover the concrete call graph below `Java_SDK_ReadImageInfo`,
  `Java_SDK_ReadThumbnail`, and `Java_SDK_ReadImage`;
- compare XApp and CamTransfer wire traffic for the same physical X-M5, card,
  format, and media item;
- identify the first deterministic divergence before the rejected
  `0x1008/0x100A/0x101B` operation;
- document the discriminator that selects the correct object-access contract;
- promote the proven behavior into a typed adapter.

### Phase 3: integrate the proven adapter

- resolve the adapter from camera/negotiation facts;
- bind its Catalog context and media references;
- route thumbnail, preview, metadata, and original download through it;
- remove superseded object-failure probes and heuristic membership logic.

### Phase 4: regression and physical acceptance

Only after all automated and physical evidence gates pass may the build be
installed as a terminal acceptance candidate.

## Required automated tests

### Resolver tests

- declared SearchMode descriptors produce the same supported filter set as the
  camera returned;
- absent format bits do not appear in UI intents;
- the same normalized facts resolve the same plan;
- unresolved facts produce `capabilityUnresolved`, not a guessed adapter;
- model name alone cannot override contradictory camera-declared facts;
- experimental evidence cannot resolve a production plan.

### Identity tests

- Catalog entries retain session, generation, SearchMode, and access-contract
  identity;
- a naked `UInt32` cannot enter thumbnail, preview, metadata, or download APIs;
- stale references are rejected before transport admission;
- references from another physical session are rejected;
- naming and serialization do not label an opaque vendor key as a standard
  ObjectHandle.

### Catalog tests

- initial Catalog completes before filtered Catalog requests;
- the complete camera-declared SearchMode is written atomically;
- count/date/order/uniqueness validation remains intact;
- no production `subtractBaseline` membership exists;
- ObjectInfo/thumbnail/download results cannot mutate membership;
- Catalog context is installed atomically with membership.

### Object-access tests

- all four object operations route through the adapter carried by the plan;
- no operation independently selects a path after failure;
- object failure does not become transport loss without socket/session evidence;
- proven transport loss terminates all generation work;
- the existing X-T5 adapter transcript remains unchanged unless separately
  approved by new evidence.

## Physical-device acceptance matrix

Automated tests and successful installation are not camera acceptance.

### X-T5 regression gate

On a fresh physical session:

- camera capability descriptors are logged with provenance;
- the expected adapter is resolved without model-name branching;
- initial Catalog succeeds;
- JPG, HEIF, and RAW Catalog membership matches the camera/XApp control for the
  controlled card;
- at least one JPG, HEIF, and RAW item completes thumbnail, preview where
  supported, and original download;
- no transaction/lane/generation regression occurs.

### X-M5 delivery gate

On the same controlled camera/card state used for XApp comparison:

- capability facts and selected adapter are logged;
- the selected adapter is justified by a camera-declared, negotiated, or
  documented protocol-adapter fact;
- initial Catalog succeeds;
- JPG and HEIF membership is camera-confirmed, not locally subtracted;
- JPG, HEIF, and RAW each complete metadata, thumbnail, and original download
  for at least one item;
- the successful paths no longer contain the current rejection pattern:
  `0x1008 -> 0x200F`, `0x100A -> 0x2010`, or `0x101B -> 0x200F` for the same
  published reference;
- there is no `transport-failed` caused by continuing after an object-contract
  rejection;
- reconnecting creates a new capability snapshot and invalidates old media
  references.

### Multi-model gate

At least one additional supported Fujifilm model must prove that resolution is
fact-driven and that no X-T5/X-M5-only conditional has become the architecture.

## Logging requirements

Diagnostics must record, without leaking media payloads:

- physical session ID and Catalog generation;
- capability fact name, normalized value, and provenance;
- resolved plan/adapter ID and evidence revision;
- SearchMode descriptor summary and chosen intent;
- Catalog activation context, declared count, decoded count, uniqueness, and
  ordered-list hash;
- media-reference identity hash, not filenames or image data;
- object-operation contract ID and response code;
- whether a failure is object-scoped or transport-terminal.

Logs must make it possible to answer: "Which camera fact selected this
contract, and did all downstream operations use the same contract?"

## Explicit non-goals and forbidden shortcuts

- no `if model == X-T5/X-M5` as the primary resolver;
- no object-operation failure as normal protocol selection;
- no D621-to-standard-ObjectHandle assumption without a proven adapter contract;
- no HEIF membership inferred by set subtraction;
- no count that merely looks plausible as protocol truth;
- no copying an XApp command sequence without restoring its surrounding state
  and proving same-device wire parity;
- no second Catalog/session owner;
- no installation or user acceptance request before the terminal device gates
  pass.

## Definition of done

The terminal target is complete only when:

1. all production object access is plan- and context-driven;
2. every production plan is traceable to camera-declared, negotiated, or
   evidence-promoted adapter facts;
3. production contains no set-subtraction or failure-driven protocol guessing;
4. X-T5 physical behavior is preserved;
5. X-M5 JPG/HEIF/RAW thumbnail and original download pass the physical matrix;
6. at least one additional model validates fact-driven resolution;
7. automated ownership, generation, resolver, identity, and error-boundary
   tests pass;
8. fresh logs prove the selected contract and successful downstream use;
9. build, install, launch, and physical-camera acceptance are reported as
   separate evidence gates.

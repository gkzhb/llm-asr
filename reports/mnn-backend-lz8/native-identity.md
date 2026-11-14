# lz8 native identity — engineering verification

Canonical and freshly rebuilt production DSO both match SHA `339840b40fbbfc0e85554a2fb627090d5b9808c0fe723a1a19aa7858dd7b700c`, 8,805,640 bytes, Build ID `183d3d4f1c4d829f5b0a2c03bf96c7d05484ffe6`.

Exact source lock `c4dff5f51d67d960dda3999ce26ae2efc6394daf69f6f0d121a784d0fc9961c2`, adopted object profile `b0b51f4be72bfb6de61ef95ed443dc68309a4032cd898f6bd128259427d80167`, baseline `1ae7d609865e0310b34ba5475f388306f1fe7cb76c68524089c918aae2441dd1`. Full configured inventory contains 742 units, linked subset 740 objects, including 162 OpenCL units; seven JNI exports are checked against real Java declarations.

Normal old-expected verifier rejection was preserved before exact identity admission. After admission, unchanged strict verifier exited 0; fresh production full-build native verification also exited 0 with current verification SHA `9d59f86265c6b62ee44757086949cd2c141a2174e02c158ed9bf16cf8f9727e2`. Independent ELF checks cover AArch64, W^X, RELRO, non-executable stack, 16KiB LOAD alignment and exact static-C++ dynamic dependencies.

The retired old production native tree (888 generated files, 257,892,718 bytes) was manifested and atomically preserved, not deleted or reused. Prior old DSO was 5,421,168 bytes; size/hash changes are expected from OpenCL units, reviewed runtime patches, checked exception mode and JNI additions. No inference speed/quality or driver compatibility conclusion follows from these facts.

Round8 complete strict offline full and current postseal now pass, including native_sources12 and native_artifact4 tests each ordinary/optimized, exact four object-boundary rejections with compiler0/no outputs, JNI7 compilation and final packaged native identity. This supersedes the earlier current-blocked status, not its historical failed receipts. It does not close parent final evidence/production-hotspot review, safe local commit, APK delivery or Android runner/device verification. Full/host/static identity does not establish OpenCL driver inference or ASR quality/performance.

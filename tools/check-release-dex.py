#!/usr/bin/env python3
"""Check a release APK for the defect that killed the link download.

commons-compress registers its zip extra fields by class and creates them reflectively. In the
shipped release build AsiExtraField came out of the shrinker as an abstract class with no members at
all, so opening any zip failed with "AsiExtraField is not a concrete class" and the app died.

Run it on the APK the release step produced:

    python3 tools/check-release-dex.py app/build/outputs/apk/standard/release/app-standard-universal-release.apk

It exits non-zero when AsiExtraField is abstract or has no members, which is the state the crash
named. Other abstract classes in the package are printed as notes only: some of them are abstract by
design in the library. Read-only, no network, no signing.
"""

import struct
import sys
import zipfile

ACC_INTERFACE = 0x0200
ACC_ABSTRACT = 0x0400
PACKAGE = "Lorg/apache/commons/compress/archivers/zip/"
MUST_BE_INSTANTIABLE = "Lorg/apache/commons/compress/archivers/zip/AsiExtraField;"
NUL = b"\x00"


def uleb128(data, i):
    result = 0
    shift = 0
    while True:
        byte = data[i]
        i += 1
        result |= (byte & 0x7F) << shift
        if not byte & 0x80:
            return result, i
        shift += 7


def zip_classes(data):
    (string_ids_size, string_ids_off, type_ids_size, type_ids_off, _proto_size, _proto_off,
     _field_size, _field_off, _method_size, _method_off,
     class_defs_size, class_defs_off) = struct.unpack_from("<12I", data, 56)

    strings = []
    for i in range(string_ids_size):
        offset = struct.unpack_from("<I", data, string_ids_off + 4 * i)[0]
        _length, start = uleb128(data, offset)
        strings.append(data[start:data.index(NUL, start)].decode("utf-8", "replace"))

    types = [strings[struct.unpack_from("<I", data, type_ids_off + 4 * i)[0]]
             for i in range(type_ids_size)]

    for i in range(class_defs_size):
        base = class_defs_off + 32 * i
        class_idx, access, _super, _ifaces, _src, _ann, class_data_off, _values = \
            struct.unpack_from("<8I", data, base)
        name = types[class_idx]
        if name.startswith(PACKAGE):
            yield name, access, class_data_off


def main():
    if len(sys.argv) != 2:
        sys.exit("usage: check-release-dex.py <apk>")

    apk = sys.argv[1]
    problems = []
    notes = []
    seen = 0
    target_seen = False
    with zipfile.ZipFile(apk) as archive:
        for entry in sorted(archive.namelist()):
            if not entry.endswith(".dex"):
                continue
            for name, access, class_data_off in zip_classes(archive.read(entry)):
                seen += 1
                if access & ACC_INTERFACE:
                    continue
                if name == MUST_BE_INSTANTIABLE:
                    target_seen = True
                    if access & ACC_ABSTRACT:
                        problems.append("%s is abstract in %s" % (name, entry))
                    elif class_data_off == 0:
                        problems.append("%s has no members at all in %s" % (name, entry))
                elif access & ACC_ABSTRACT:
                    notes.append("%s is abstract in %s" % (name, entry))

    if seen == 0:
        sys.exit("no commons-compress zip classes found in %s: was the dependency removed?" % apk)
    if not target_seen:
        sys.exit("AsiExtraField is missing from %s: was the zip reader removed?" % apk)

    if notes:
        print("note: %d other classes in the package are abstract (expected for some):" % len(notes))
        for note in notes:
            print("  " + note)

    if problems:
        print("release dex check failed (%d zip classes inspected):" % seen)
        for problem in problems:
            print("  " + problem)
        sys.exit(1)

    print("release dex check passed: AsiExtraField is concrete with members (%d zip classes)" % seen)


if __name__ == "__main__":
    main()

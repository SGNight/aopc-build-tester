#!/usr/bin/env python3.11
# SPDX-License-Identifier: MIT
"""check-identity-copy.py -- the tester's copy of the port's property table.

The Build Tester cannot read the port's own table: the file is root's and
the directory is 0700, so the app carries a copy of the parts it measures
and asks them from that copy.

A copy that is not the table is a hole in two directions:

  a name the table hides and the tester does not ask about is a name the
  tester's own report never mentions, and its absence reads as "nothing to
  report"; and a name the tester asks that the table does not carry is a
  name the tester measures against a value the port does not hold.

So the two are compared at build time and the build fails when they differ.

  check-identity-copy.py <identity.env> <ProbeActivity.java> [InputManagerGlobal.java]
                           [ace-emulator-rules.tsv]

Three lists are compared, and each against a different half of the table:

  IDENTITY       the names the table gives a VALUE to.  The tester's copy
                 carries the expected value, and it must be the table's.
  ABSENT_MARKS   the names the table declares absent.  Every one of them
                 must be absent in the table.
  PORT_MARKS     the port's own marks: the blindfold's names for the uids
                 the installation has.  They are asked with the app's own
                 uid, and the table must declare every one of them absent.

A name the app asks and the table does NOT carry is not a defect: the
table is a lookup OVERLAY, so a name it does not name falls through to the
port's own value, and there are names whose port-own value is already the
right one (the bootloader is locked, the verified state is green).  Those
are named in PORT_OWN below, and a name the app asks that is in neither
the table nor PORT_OWN fails the build: that is a name measured against a
value nobody holds.
"""
import os
import re
import sys

# The uid-scoped blindfold names: the switch and its two siblings, each
# carrying the app's own uid in the name.
UID_MARK = re.compile(
    r"^persist\.(aopc\.emulator|teambr\.emulator)\.(\d+)\.hide_input$"
    r"|^persist\.aopc\.h\.(\d+)$")

# The names the app asks that the table does NOT carry, and the reason each
# one is right as it is.
#
# The table is a lookup overlay: a name it does not name falls through to
# the port's own value.  These are the names whose PORT's own value is
# already the phone's answer, so the table has nothing to add:
#
#   ro.boot.flash.locked       the port answers 1, and a phone answers 1.
#   ro.boot.verifiedbootstate  the port answers green, and so does a phone.
#
# Measured against a real POCO 23049PCD8I over USB, 2026-12-18.
PORT_OWN = {
    "ro.boot.flash.locked":
        "the port answers 1 and a phone answers 1",
    "ro.boot.verifiedbootstate":
        "the port answers green and a phone answers green",
}


def read_table(path):
    """The table, as an ordered map: name -> value, or None for absent."""
    table = {}
    with open(path, encoding="utf-8") as handle:
        for raw in handle:
            line = raw.strip()
            if not line or line.startswith("#"):
                continue
            if line.startswith("absent."):
                table[line[len("absent."):]] = None
                continue
            name, _, value = line.partition("=")
            table[name] = value
    return table


def pattern_covers(pattern, name):
    """Does one of the table's PATTERNS cover this name?

    A name with a '*' in it is a pattern: the '*' stands for the part that
    moves -- the uid -- so the pattern covers every name of that shape.  This
    is the reader's own rule (patches/android/bionic 0010), and the tester
    has to read the table the way the reader does.
    """
    if "*" not in pattern:
        return False
    prefix, _, suffix = pattern.partition("*")
    return (len(name) >= len(prefix) + len(suffix)
            and name.startswith(prefix) and name.endswith(suffix))


def table_patterns(table):
    """The table's patterns: the absent names that carry a '*'."""
    return [name for name, value in table.items() if value is None and "*" in name]


def table_carries(table, name):
    """The table carries the name: exactly, or through one of its patterns."""
    if name in table:
        return True
    return any(pattern_covers(pattern, name) for pattern in table_patterns(table))


def table_hides(table, name):
    """The table declares the name absent: exactly, or through a pattern."""
    if name in table:
        return table[name] is None
    return any(pattern_covers(pattern, name) for pattern in table_patterns(table))


def strip_comments(source):
    """The Java without its comments: a name in a comment is not a name."""
    source = re.sub(r"/\*.*?\*/", "", source, flags=re.S)
    source = re.sub(r"//[^\n]*", "", source)
    return source


def java_block(source, name, kind):
    """One of the app's arrays, as text."""
    match = re.search(kind + r"\s+" + name + r"\s*=\s*\{(.*?)\n    \};",
                      source, re.S)
    return match.group(1) if match else None


def java_names(source, name):
    """The strings of one of the app's name arrays."""
    block = java_block(source, name, r"String\[\]")
    if block is None:
        return None
    return re.findall(r'"([^"]+)"', block)


def java_pairs(source, name):
    """The pairs of one of the app's name/value arrays."""
    block = java_block(source, name, r"String\[\]\[\]")
    if block is None:
        return None
    return re.findall(r'\{"([^"]+)",\s*"([^"]*)"\}', block)


def framework_shape(path):
    """The name the FRAMEWORK writes: its own prefix and suffix.

    The framework writes the blindfold's property as
    HIDE_INPUT_PROPERTY_PREFIX + uid + HIDE_INPUT_PROPERTY_SUFFIX.  The
    table has to hide that name, and the tester has to ask it: if the
    framework renames the property, the table's pattern goes stale and the
    tester's list goes stale with it, and nothing else would say so.
    """
    try:
        with open(path, encoding="utf-8") as handle:
            source = handle.read()
    except OSError:
        return None
    prefix = re.search(r'HIDE_INPUT_PROPERTY_PREFIX\s*=\s*"([^"]*)"', source)
    suffix = re.search(r'HIDE_INPUT_PROPERTY_SUFFIX\s*=\s*"([^"]*)"', source)
    if prefix is None or suffix is None:
        return None
    return prefix.group(1), suffix.group(1)


def rule_properties(path):
    """The property conditions of the anti-cheat's own rules.

    A rule is a list of conditions, and each condition is
    "type_N=<n>|data_N=<value>": type 1 is a path and type 2 is a property,
    whose value follows the name and a colon.  These are the records whose
    checks decide whether a brand fires -- and so whether the verdict is a
    brand's name or UnknownX86 -- so a name the table hides and the tester
    does not ask about is a name nothing measures.
    """
    try:
        with open(path, encoding="utf-8") as handle:
            text = handle.read()
    except OSError:
        return None
    names = set()
    for match in re.finditer(r"type_\d+=2\|data_\d+=([^:|]+)", text):
        names.add(match.group(1).strip())
    return names


def main():
    if len(sys.argv) not in (3, 4, 5):
        print("usage: check-identity-copy.py <identity.env> <ProbeActivity.java> "
              "[InputManagerGlobal.java] [ace-emulator-rules.tsv]",
              file=sys.stderr)
        return 2
    table_file, java_file = sys.argv[1], sys.argv[2]

    with open(java_file, encoding="utf-8") as handle:
        java = strip_comments(handle.read())

    table = read_table(table_file)
    problems = []

    # 1. the names the table gives a value to.
    pairs = java_pairs(java, "IDENTITY")
    if pairs is None:
        print("!! the app has no IDENTITY array", file=sys.stderr)
        return 1
    for name, value in pairs:
        if name in table:
            if table[name] != value:
                problems.append("the app expects %s=%s and the table says %s"
                                % (name, value, table[name]))
        elif table_hides(table, name):
            problems.append("the app expects %s=%s and the table hides it"
                            % (name, value))
        elif name not in PORT_OWN:
            problems.append("the app asks %s=%s and neither the table nor "
                            "PORT_OWN holds it" % (name, value))

    # 2. the names the table declares absent.
    absent_marks = java_names(java, "ABSENT_MARKS")
    if absent_marks is None:
        print("!! the app has no ABSENT_MARKS array", file=sys.stderr)
        return 1
    for name in absent_marks:
        if not table_carries(table, name):
            problems.append("the app asks %s and the table does not carry it"
                            % name)
        elif not table_hides(table, name):
            problems.append("the app expects %s to be absent and the table "
                            "gives it the value %s" % (name, table[name]))

    # 3. the port's own marks: the blindfold's names, for the uids the
    #    installation has.  The two lists in the app (PORT_MARKS and
    #    PORT_MARKS_UID) together must be the table's own set of them.
    port_marks = java_names(java, "PORT_MARKS")
    port_marks_uid = java_names(java, "PORT_MARKS_UID")
    if port_marks is None or port_marks_uid is None:
        print("!! the app has no PORT_MARKS or PORT_MARKS_UID array",
              file=sys.stderr)
        return 1
    asked = list(port_marks) + list(port_marks_uid)
    for name in asked:
        if not table_carries(table, name):
            problems.append("the app asks %s and the table does not carry it"
                            % name)
        elif not table_hides(table, name):
            problems.append("the app expects %s to be absent and the table "
                            "gives it the value %s" % (name, table[name]))

    # 4. the marks that cannot be hidden: they are asked, and the table
    #    gives them a VALUE (they are visible on purpose), so they are not
    #    in the absent half.
    port_marks_open = java_names(java, "PORT_MARKS_OPEN")
    if port_marks_open is None:
        print("!! the app has no PORT_MARKS_OPEN array", file=sys.stderr)
        return 1
    for name in port_marks_open:
        if name not in table:
            problems.append("the app asks %s and the table does not carry it"
                            % name)
        elif table_hides(table, name):
            problems.append("the app expects %s to be VISIBLE and the table "
                            "declares it absent" % name)

    # Every PATTERN the table declares must be asked by the tester: a shape
    # that nothing asks is a shape that is never measured, and the report
    # would not mention it.
    for pattern in table_patterns(table):
        if not any(pattern_covers(pattern, name)
                   for name in list(absent_marks) + asked):
            problems.append("the table hides the shape %s and the tester asks "
                            "no name of it" % pattern)

    # The table's own uid-scoped names, the ones the app must ask about.
    in_table = sorted(n for n, v in table.items()
                       if v is None and UID_MARK.match(n))
    for name in in_table:
        if name not in asked:
            problems.append("the table hides %s and the tester does not ask "
                            "it" % name)

    # The name the framework writes, and the table that has to hide it.
    # The file is the tree's, and the tree is not always here: a file that
    # is not there is skipped, and one that IS there and cannot be read is
    # an error.
    if len(sys.argv) >= 4 and os.path.exists(sys.argv[3]):
        shape = framework_shape(sys.argv[3])
        if shape is None:
            print("!! the framework's own property name could not be read from %s"
                  % sys.argv[3], file=sys.stderr)
            return 1
        prefix, suffix = shape
        written = prefix + "0" + suffix
        if not table_hides(table, written):
            problems.append("the framework writes %s and the table does not "
                            "hide it" % written)
        if not any(name.startswith(prefix) and name.endswith(suffix)
                   for name in asked):
            problems.append("the app asks no name of the shape the framework "
                            "writes (%s)" % written)

    # The anti-cheat's own property conditions: the tester has to ask
    # every one of them, and the table has to carry it.
    if len(sys.argv) == 5:
        wanted = rule_properties(sys.argv[4])
        if wanted is None:
            print("!! the anti-cheat's own rule table could not be read from %s"
                  % sys.argv[4], file=sys.stderr)
            return 1
        asked_names = set(absent_marks) | set(name for name, _ in pairs)
        for name in sorted(wanted):
            if name not in asked_names:
                problems.append("the anti-cheat's rules read %s and the tester "
                                "does not ask it" % name)
            if not table_carries(table, name):
                problems.append("the anti-cheat's rules read %s and the table "
                                "does not carry it" % name)

    for problem in problems:
        print("!! " + problem)
    if problems:
        print("!! the tester's copy of the property table is not the port's "
              "table", file=sys.stderr)
        return 1

    print("the tester's copy of the property table is the port's table: "
          "%d name(s) with a value, %d absent, %d of the port's own marks, "
          "%d that cannot be hidden"
          % (len(pairs), len(absent_marks), len(asked), len(port_marks_open)))
    if len(sys.argv) == 5:
        print("and every property condition of the anti-cheat's own rules is "
              "asked for")
    return 0


if __name__ == "__main__":
    sys.exit(main())

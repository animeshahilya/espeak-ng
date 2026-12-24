# Unicode Character Database Tools

----------

The Unicode Character Database (UCD) Tools is a set of Python tools and a
[C library](src/include/ucd/ucd.h) with a C++ API binding. The Python tools
are designed to support extracting and processing data from the text-based
UCD source files, while the C library is designed to provide easy access to
this information within a C or C++ program.

The project uses and supports the following sources of Unicode codepoint data:

*  [Unicode Character Database](http://www.unicode.org/Public/11.0.0/ucd/) 11.0.0
*  [Unicode Emoji](http://www.unicode.org/Public/emoji/11.0/) 11.0 (UTR #51)
*  [ConScript Unicode Registry](http://www.evertype.com/standards/csur/)

## Building

This copy is built by `CMakeLists.txt` as part of eSpeak NG; the upstream
autotools files, documentation and tests are not kept here.

## Updating the UCD Data

Unpack the UCD files of the new Unicode version (e.g. `17.0.0`) into a folder
and run, from this one:

	python tools/case.py UCD_FOLDER VERSION > src/case.c
	python tools/categories.py UCD_FOLDER VERSION > src/categories.c
	python tools/scripts.py UCD_FOLDER VERSION > src/scripts.c

`src/proplist.c` is written by hand. The following flags are supported:

| Flag        | Description |
|-------------|-------------|
| --with-csur | Add ConScript Unicode Registry data. |

## Bugs

Report bugs to the [ucd-tools issues](https://github.com/rhdunn/ucd-tools/issues)
page on GitHub.

## License Information

UCD Tools is released under the GPL version 3 or later license.

The UCD data files in `data/ucd` are downloaded from the UCD website and are
licensed under the [Unicode Terms of Use](COPYING.UCD). These data files are
used in their unmodified form. They have the following Copyright notice:

    Copyright © 1991-2014 Unicode, Inc. All rights reserved.

The files in `data/csur` are based on the information from the ConScript
Unicode Registry maintained by John Cowan and Michael Everson.

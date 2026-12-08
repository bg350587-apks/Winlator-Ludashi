#!/bin/bash
set -euo pipefail

rm -rf build64
mkdir -p build64
cd build64
cmake .. -DCMAKE_TOOLCHAIN_FILE=../cross-arm64.cmake
make -j8
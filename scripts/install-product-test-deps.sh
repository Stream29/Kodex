#!/usr/bin/env bash
set -euo pipefail

# All test dependencies are in Ubuntu. Keep the runner's regional mirror and
# signing keys without refreshing unrelated third-party repositories.
sources=/etc/apt/sources.list.d/ubuntu.sources
test -s "$sources"
apt=(sudo apt-get -o "Dir::Etc::sourcelist=$sources" -o Dir::Etc::sourceparts=-)
"${apt[@]}" update --error-on=any
"${apt[@]}" install -y "$@"

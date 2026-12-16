# Invalid spec: references undeclared global g_missing (should exit 3)
global g_file = 0

[contract FileProtocolRace$SharedFile#write]
pre (= g_missing 1) "Undeclared global reference"
writes false

# Wrong annotation: bad rule is already violated in initial state (warning + RACE_FOUND)
global g_file = 2
bad (= g_file 2)

[contract FileProtocolRace$SharedFile#open]
update g_file = 1

# Wrong annotation: overly strict precondition that even SafeWorker cannot satisfy (RACE_FOUND)
global g_file = 0

[contract FileProtocolRace$SharedFile#open]
update g_file = 1

[contract FileProtocolRace$SharedFile#write]
pre (= g_file 99) "Impossible precondition (wrong annotation)"
writes false

[contract FileProtocolRace$SharedFile#close]
update g_file = 0

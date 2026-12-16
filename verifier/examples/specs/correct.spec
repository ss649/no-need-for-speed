# Control spec: valid protocol (SafeWorker -> SAFE, BuggyWorker -> RACE_FOUND)
global g_file = 0
bad (= g_file 2)

[contract FileProtocolRace$SharedFile#open]
update g_file = (ite (= g_file 0) 1 g_file)

[contract FileProtocolRace$SharedFile#write]
pre (= g_file 1) "SharedFile.write() requires file to be OPEN"
writes false

[contract FileProtocolRace$SharedFile#close]
update g_file = 0

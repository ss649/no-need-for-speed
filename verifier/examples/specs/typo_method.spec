# Invalid spec: typo in method name (should exit 3)
global g_file = 0

[contract FileProtocolRace$SharedFile#flsuh]
update g_file = 1

# Invalid spec: typo in class name (should exit 3)
global g_file = 0

[contract FileProtocolRace$NonExistentFile#open]
update g_file = 1

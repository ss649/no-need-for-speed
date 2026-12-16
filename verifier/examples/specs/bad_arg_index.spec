# Invalid spec: $arg0 out of bounds on 0-argument method write() (should exit 3)
global g_file = 0

[contract FileProtocolRace$SharedFile#write]
update g_file = $arg0

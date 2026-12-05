@echo off
title PoseCraft Relay
rem Starts the PoseCraft relay. Needs Java 21 or newer.
rem It only accepts connections from this PC (127.0.0.1): the playit.gg agent, running on this
rem PC, carries players' connections to it. Your home IP stays private and no firewall port opens.
rem Closing this window stops the relay.
java -jar "%~dp0posecraft-relay.jar" --bind 127.0.0.1 --port 25580 %*
pause

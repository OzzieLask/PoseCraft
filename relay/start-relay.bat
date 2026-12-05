@echo off
rem Starts the PoseCraft relay. Needs Java 21 or newer.
rem Players connect to port 25580. Share it with playit.gg (recommended: hides your home IP).
rem Add --offline only for local testing with unofficial (dev) accounts.
java -jar "%~dp0posecraft-relay.jar" --port 25580 %*
pause

# 0.0.8

* Fixed waterlogged blocks in structures (1.21.1+)
* Fixed trees being cut in half by generated gateways
* Gateways no longer generate into other structures
* Fixed ice and jungle gateway weird generation

# 0.0.7

* Added `generatePortalsAutomatically` command and config to toggle automatic portal generation
* Fixed desyncs when teleporting on a vehicle
* Fixed concurrent access, race conditions, and chunk errors

# 0.0.6

* Prevent gateways outside the world border
* Added structurify compat

# 0.0.5

* Fixed issues with config loading
* Config now generates immediately
* Added admin commands to create portals

# 0.0.4

* Removed unsafe randoms

# 0.0.3

* Fixed a crash on dedicated Forge
* Fixed a crash with C2ME
* Increased retry count to have less ocean portals and other errors

# 0.0.2

* Portals now generate their target structure rather than searching for it, reducing initial loading time
* Generated structures are now less likely to be buried
* Fixed Sus sand/gravels loot tables
* Fixed sounds not sounding
* Increased portal cooldown to avoid unexpected back teleportation

# 0.0.1

* Initial release
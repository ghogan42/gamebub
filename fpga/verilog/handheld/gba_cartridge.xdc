########################################
# Cartridge bus I/O timing (physical GBA cartridge)
########################################
# Only included in GBA core builds (see CORE_FILES in build_core.py): the register names
# don't exist in other cores, and XDC files can't contain conditionals.
#
# The cartridge outputs come from registers that drive only their pin (see CartridgeController). Place
# them in the I/O blocks, so that the output timing is the same in every build: with the registers in
# the fabric, some builds hung while saving to an original cartridge's Flash chip.
set_property IOB TRUE [get_cells -quiet -hierarchical -filter {NAME =~ *gba/cart/pin_n*_reg* || NAME =~ *gba/cart/pinADLo_reg* || NAME =~ *gba/cart/pinAHi_reg*}]
# Everything else that can change these outputs is static while a game runs (e.g. emulated cartridge
# enable).
set_max_delay 48.0 -datapath_only -from [all_registers] -to [get_ports {cart_bank0[*] cart_bank1[*] cart_bank2[*] cart_bank0_dir cart_bank1_dir cart_bank2_dir}]
set_max_delay 6.0 -datapath_only -from [get_cells -quiet -hierarchical -filter {NAME =~ *gba/cart/pin_n*_reg* || NAME =~ *gba/cart/pinADLo_reg* || NAME =~ *gba/cart/pinAHi_reg* || NAME =~ *oddrCartNCS/inner*}] -to [get_ports {cart_bank0[*] cart_bank1[*] cart_bank2[*] cart_bank3[0] cart_bank3[1] cart_bank3[2] cart_pin30}]
# The direction registers each drive a whole bank and its level shifter, so they stay in the fabric.
set_max_delay 9.0 -datapath_only -from [get_cells -quiet -hierarchical -filter {NAME =~ *gba/cart/pinADLoDir_reg* || NAME =~ *gba/cart/pinAHiDir_reg*}] -to [get_ports {cart_bank0[*] cart_bank1[*] cart_bank2[*] cart_bank0_dir cart_bank1_dir cart_bank2_dir}]
# Read data is captured in the fabric. Keep the path short, for slow cartridges.
set_max_delay 5.0 -datapath_only -from [get_ports {cart_bank0[*] cart_bank1[*] cart_bank2[*]}] -to [get_pins -quiet -hierarchical -filter {NAME =~ *gba/cart/regReadData_reg*/D}]

package gba.cart

import chisel3._

/// Signals for the pins of a physical GBA cartridge. All of these come directly from registers, except
/// nCS: these are the values for the first and second half of the *next* clock cycle, to be registered
/// by a DDR output register.
class CartridgePins extends Bundle {
  val nWR = Bool()
  val nRD = Bool()
  val nCSFirstHalf = Bool()
  val nCSSecondHalf = Bool()
  val nCS2 = Bool()
  val ADLoOut = UInt(16.W)
  val ADLoDir = Bool()  // 1 for output, 0 for input
  val AHiOut = UInt(8.W)
  val AHiDir = Bool()  // 1 for output, 0 for input
}

/// Physical GBA cartridge interface, with some additional signals to help with emulated cartridges.
class CartridgeInterface extends Bundle {
  /// System clock (selectable)
  val phi = Output(Bool())
  /// Write select
  val nWR = Output(Bool())
  /// Read select
  val nRD = Output(Bool())
  /// ROM chip select
  val nCS = Output(Bool())
  /// AD0-15: Lower 16-bit of the address / 16-bit ROM data
  val ADLoIn = Input(UInt(16.W))
  val ADLoOut = Output(UInt(16.W))
  val ADLoDir = Output(Bool())  // 1 for output, 0 for input
  /// A16-23: Upper 8-bit of ROM address / 16-bit SRAM data
  val AHiIn = Input(UInt(8.W))
  val AHiOut = Output(UInt(8.W))
  val AHiDir = Output(Bool())  // 1 for output, 0 for input
  /// SRAM chip select
  val nCS2 = Output(Bool())
  /// Interrupt request or DMA request (active-high)
  val IRQ = Input(Bool())

  /// Outputs for a physical cartridge (inactive if `isEmulated`). The other outputs have the timing
  /// that an emulated cartridge expects, and may glitch.
  val pins = Output(new CartridgePins)

  /// Non-physical signals to improve timing of emulated cartridge.

  /// Whether a new address has been placed on the bus.
  /// This is redundant information: a cycle later, nCS or nCS2 will drop low. However, this
  /// allows the emulated cartridge to start handling an access earlier.
  val reqStart = Output(Bool())
  /// Whether this request is for ROM.
  val reqRom = Output(Bool())
  /// Whether this request will be a read (0) or write (1)
  val reqWrite = Output(Bool())
  /// The address of the request
  val reqAddress = Output(UInt(24.W))
  /// Whether the current read request will be sampled at the next clock cycle.
  /// If this is high, and the read data is not yet valid, the whole system should be disabled until it is ready.
  val reqEnd = Output(Bool())
  /// Set to true if this is an emulated cartridge: read data will be sampled
  /// one cycle later allowing for improved timing.
  val isEmulated = Input(Bool())
  /// (Emulated cartridge) whether it has GPIO (registers at 0xC4-0xC9) / EEPROM (in ROM region 2),
  /// which are selected on the nCS falling edge.
  val emuHasGpio = Input(Bool())
  val emuHasEeprom = Input(Bool())
}
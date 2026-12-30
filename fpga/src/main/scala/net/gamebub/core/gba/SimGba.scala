package net.gamebub.core.gba

import chisel3._
import _root_.circt.stage.ChiselStage
import chisel3.util.{Cat, RegEnable, SRAM}
import gba._
import gba.apu.ApuOutput
import gba.cart.emu.{EmulatedCartridge, VerificationEmulatedCartridge}
import gba.ppu.PpuOutput
import lib.log.{Log, Logger}
import lib.mem.{MemoryInterface, PipelineMemoryInterface}

object SimGba extends App {
  Log.setDefaultLevel(Log.Level.Warning)
  sys.env.get("LOG_LEVELS") match {
    case Some(value) => Log.setLevelsFromString(value)
    case None =>
  }

  // SIM_PHYSICAL_CART=1: serve ROM like a physical cartridge (see SimGba.physicalCart).
  val physicalCart = sys.env.get("SIM_PHYSICAL_CART").contains("1")
  // SIM_SLOW_CART=1 (with SIM_PHYSICAL_CART): model a slower cartridge chip/bus turnaround.
  val slowCart = sys.env.get("SIM_SLOW_CART").contains("1")
  // SIM_PHYSICAL_FLASH=1 (with SIM_PHYSICAL_CART): cart Flash save is a physical MX29L010 model.
  val physicalFlash = sys.env.get("SIM_PHYSICAL_FLASH").contains("1")
  // SIM_BUSHOLD=1 (with SIM_PHYSICAL_FLASH): model bus-hold on the save data lines (A16-23) with a
  // cart that drives high weakly (e.g. EZ-Flash Omega through the 74LVCH16T245's bus-hold).
  val busHold = sys.env.get("SIM_BUSHOLD").contains("1")

  ChiselStage.emitSystemVerilogFile(
    new SimGba(physicalCart, slowCart, physicalFlash, busHold),
    args,
    firtoolOpts = Array(
      "--preserve-aggregate=1d-vec",
      "-enable-layers=Verification",
      "-enable-layers=Verification.Assert",
      "-enable-layers=Verification.Assume",
      "-enable-layers=Verification.Cover",
    )
  )
}

/// @param physicalCart Run the cartridge controller in physical-cartridge mode (isEmulated = false)
///   with ROM data served from the physical bus signals (address latched on nCS falling edge,
///   incremented on nRD rising edge), like a real Game Pak. Backup memory and GPIO still come from
///   the emulated cartridge.
///   slowCart: (physical mode) ROM data is only valid once nRD has been low for 2 cycles, or 1 cycle
///   if the data bus was already an input (no bus turnaround) -- garbage otherwise.
///   physicalFlash: (physical mode) the cart's Flash save is modelled from the physical bus signals
///   like a Macronix MX29L010 (command state machine, ID C2/09, empty contents). Conservative timing:
///   the address is latched when /WE (or /CE) falls only if it was already driven and stable in the
///   previous cycle; data is latched from the last cycle /WE is low.
///   busHold: (physical Flash) the save data lines keep their last level (bus-hold); the cart can pull
///   a bit low but can't raise a bit that is held low.
class SimGba(physicalCart: Boolean = false, slowCart: Boolean = false, physicalFlash: Boolean = false,
    busHold: Boolean = false) extends Module {
  val io = IO(new Bundle {
    val enable = Input(Bool())
    val ppu = Output(new PpuOutput)
    val keypad = Input(new Keypad.State)
    val apu = Output(new ApuOutput)

    val configGBPlayer = Input(Bool())

    val emuCartConfig = Input(new EmulatedCartridge.Config)
    val emuCartRomSize = Input(UInt(25.W))
    val emuCartBackup = Flipped(new MemoryInterface(addressWidth = 17, dataWidth = 8))
    val emuCartStall = Output(Bool())
  })

  // Cycle markers for trace logs (only emitted when LOG_LEVELS enables sim.cycle:debug).
  val cycleLogger = Logger("sim.cycle", enable = io.enable)
  val regCycle = RegInit(0.U(32.W))
  when (io.enable) {
    regCycle := regCycle + 1.U
  }
  cycleLogger.debug(cf"---- cycle ${regCycle}")

  val gba = Module(new GBA())
  gba.io.enable <> io.enable
  gba.io.configGBPlayer := io.configGBPlayer
  gba.io.ppu <> io.ppu
  gba.io.keypad <> io.keypad
  gba.io.apu <> io.apu

  // BIOS, to be filled in by verilator simulator
  val biosRom = {
    val rom = SyncReadMem(16 * 1024 / 4, UInt(32.W))
    // dontTouch: hack to ensure Chisel doesn't optimize the mem out
    val temp = dontTouch(WireDefault(false.B))
    when (temp) {
      rom.write(0.U, 0.U)
    }
    rom
  }
  gba.io.biosRom.data := biosRom.read(gba.io.biosRom.address, gba.io.biosRom.read)

  // EWRAM
  val ewram = SRAM.masked(128 * 1024, Vec(2, UInt(8.W)), numReadPorts = 0, numWritePorts = 0, numReadwritePorts = 1)
  val ewramPort = ewram.readwritePorts(0)
  ewramPort.address := gba.io.ewram.address
  ewramPort.enable := gba.io.ewram.enable
  ewramPort.isWrite := gba.io.ewram.write
  ewramPort.mask.get := gba.io.ewram.writeStrobe.asBools
  ewramPort.writeData := gba.io.ewram.dataWrite.asTypeOf(ewramPort.writeData)
  gba.io.ewram.dataRead := ewramPort.readData.asUInt
  gba.io.ewram.done := true.B

  // Emulated cartridge
  val emuCart = Module(new EmulatedCartridge)
  emuCart.io.config := io.emuCartConfig
  emuCart.io.romSize := io.emuCartRomSize
  emuCart.io.imuAccelX := 0x3A0.U
  emuCart.io.imuAccelY := 0x3A0.U
  emuCart.io.imuGyroZ := DontCare  // No gyro support in simulator
  emuCart.io.rtcDataWrite := false.B
  emuCart.io.rtcDataIn := DontCare
  emuCart.io.rtcDataSelect := DontCare
  io.emuCartStall := emuCart.io.stall
  gba.io.cartridge <> emuCart.io.interface
  io.emuCartBackup <> emuCart.io.backup
  emuCart.io.interfaceEnable := gba.io.enable

  // Cartridge ROM, to be filled in by verilator simulation
  val cartRom = {
    val rom = SyncReadMem(32 * 1024 * 1024 / 2, UInt(16.W))
    // dontTouch: hack to ensure Chisel doesn't optimize the mem out
    val temp = dontTouch(WireDefault(false.B))
    when (temp) {
      rom.write(0.U, 0.U)
    }
    rom
  }
  // Simulate ROM access
  val romBusy = RegInit(false.B)
  val romBusyAddress = Reg(UInt(24.W))
  val romCounter = Reg(UInt(4.W))
  val romAccessWaitCycles = 1 // minimum 1
  emuCart.io.rom.ready := true.B
  when (romBusy) {
    emuCart.io.rom.ready := false.B
    romCounter := romCounter - 1.U
    when (romCounter === 0.U) {
      romBusy := false.B
      emuCart.io.rom.ready := true.B
    }
  }
  when (emuCart.io.rom.enable && emuCart.io.rom.ready) {
    romCounter := romAccessWaitCycles.U
    romBusy := true.B
    romBusyAddress := emuCart.io.rom.address
  }
  emuCart.io.rom.dataRead := cartRom.read(romBusyAddress, romBusy && romCounter === 1.U)

  if (physicalCart) {
    val cart = gba.io.cartridge
    // The registered outputs that drive the real cartridge pins (see CartridgeController). nCS, nCS2
    // and nWR change on the falling clock edge; this model samples them at the end of the cycle.
    val pins = cart.pins
    // nCS comes from a DDR output register: its level in the first and second half of this cycle.
    val nCSFirstHalf = RegNext(pins.nCSFirstHalf, true.B)
    val pin_nCS = RegNext(pins.nCSSecondHalf, true.B)
    val prevNRD = RegNext(pins.nRD, true.B)
    // Like a real Game Pak: A0-15 are latched when nCS falls and auto-increment on each nRD rising
    // edge; A16-23 are live address lines, valid from when nCS falls (constant within a burst, which
    // never crosses a 128 KiB page).
    val regLatchedLow = RegInit(0.U(16.W))
    val nextLatchedLow = WireDefault(regLatchedLow)
    val regHigh = RegInit(0.U(8.W))
    val nextHigh = WireDefault(regHigh)
    when (!pin_nCS && nCSFirstHalf) {
      nextLatchedLow := pins.ADLoOut
      nextHigh := pins.AHiOut
    } .elsewhen (!pin_nCS && pins.nRD && !prevNRD) {
      nextLatchedLow := regLatchedLow + 1.U
    }
    regLatchedLow := nextLatchedLow
    regHigh := nextHigh
    val regLatchedAddress = Cat(regHigh, regLatchedLow)
    // A16-23 are live address lines during a ROM access: they must not change while nCS is low.
    // (Checked on the value just before the clock edge, i.e. the second half of the previous cycle,
    // since the controller may change A16-23 mid-cycle.)
    val lateBad = RegNext(io.enable && !pin_nCS && !nCSFirstHalf && pins.AHiDir && pins.AHiOut =/= regHigh, false.B)
    val lateValue = RegNext(pins.AHiOut)
    val lateHigh = RegNext(regHigh)
    when (lateBad) {
      printf(cf"CARTBUS: A16-23 changed during ROM access (latched=${lateHigh}%x now=${lateValue}%x)\n")
    }
    // Read ahead so the data for the latched address is valid the cycle nRD goes low (async ROM).
    val romData = cartRom.read(Cat(nextHigh, nextLatchedLow), true.B)
    // Per-cycle cartridge bus waveform (only when LOG_LEVELS enables sim.cartbus:debug).
    Logger("sim.cartbus", enable = io.enable).debug(
      cf"CS=${pin_nCS} CS2=${pins.nCS2} RD=${pins.nRD} WR=${pins.nWR} " +
      cf"AD=${Mux(pins.ADLoDir, pins.ADLoOut, cart.ADLoIn)}%x out=${pins.ADLoDir} " +
      cf"AH=${Mux(pins.AHiDir, pins.AHiOut, cart.AHiIn)}%x out=${pins.AHiDir}")
    // ROM-area writes (GPIO/RTC, flash cart registers): data must be on the bus before nWR falls (nWR
    // changes mid-cycle, so compare with the first half of the cycle), and must be the intended data
    // when nWR rises (also mid-cycle, so it must still be there at the end of the first half).
    locally {
      val prevWr = RegNext(pins.nWR, true.B)
      val firstHalf = (!clock.asBool).asClock
      val prevAdDriven = withClock(firstHalf) { RegNext(pins.ADLoDir, false.B) }
      val prevAd = withClock(firstHalf) { RegNext(pins.ADLoOut) }
      val lastLowAd = RegEnable(pins.ADLoOut, !pins.nWR)
      when (io.enable && pins.nCS2 && pins.nWR && !prevWr && !(prevAdDriven && prevAd === lastLowAd)) {
        printf(cf"CARTBUS: ROM write data not held until /WR rose (low=${lastLowAd}%x now=${prevAd}%x driven=${prevAdDriven})\n")
      }
      // Compare with what the bus asked for.
      import chisel3.util.experimental.BoringUtils
      val busData = BoringUtils.bore(gba.cart.io.busTargetRom.dataWrite)
      val inWrite = BoringUtils.bore(gba.cart.state) === _root_.gba.cart.CartridgeController.State.RomStage1 &&
        BoringUtils.bore(gba.cart.currentIsWrite)
      when (io.enable && inWrite && !(pins.ADLoDir && pins.ADLoOut === busData)) {
        printf(cf"CARTBUS: wrong ROM write data (pins=${pins.ADLoOut}%x driven=${pins.ADLoDir} bus=${busData}%x)\n")
      }
      when (io.enable && !pin_nCS && !pins.nWR && prevWr &&
          !(prevAdDriven && pins.ADLoDir && prevAd === pins.ADLoOut)) {
        printf(cf"CARTBUS: ROM write data not set up before /WR fell (prev=${prevAd}%x driven=${prevAdDriven} now=${pins.ADLoOut}%x)\n")
      }
    }
    val gpioAddress = regLatchedAddress >= (0xC2 / 2).U && regLatchedAddress <= (0xC8 / 2).U
    cart.isEmulated := false.B
    // Beyond the end of the ROM, the bus floats to the latched (halfword) address.
    val outOfBounds = Cat(regLatchedAddress, 0.U(1.W)) > io.emuCartRomSize
    val romCartData = Mux(outOfBounds, regLatchedLow, romData)
    val romBusData = WireDefault(romCartData)
    if (slowCart) {
      val regReadLowCycles = RegInit(0.U(4.W))
      regReadLowCycles := Mux(pins.nRD, 0.U, Mux(regReadLowCycles.andR, regReadLowCycles, regReadLowCycles + 1.U))
      val prevDataDirOut = RegNext(pins.ADLoDir, true.B)
      val readLowCycles = regReadLowCycles + 1.U  // including this cycle
      val valid = readLowCycles >= 2.U || !prevDataDirOut
      when (!valid) {
        romBusData := ~romCartData
      }
    }
    when (!pin_nCS && !pins.nRD && !gpioAddress) {
      cart.ADLoIn := romBusData
    }

    if (physicalFlash) {
      val flashLogger = Logger("sim.flash", enable = io.enable)
      val ce = !pins.nCS2
      val we = !pins.nWR
      val oe = !pins.nRD
      val prevActive = RegNext(ce && we, false.B)
      // Whether AD0-15 was driven with the same value for the *whole* previous cycle: the controller
      // can change it mid-cycle (clock.asBool), so also sample during the first (clock high) half.
      val adFirstHalfDriven = withClock((!clock.asBool).asClock) { RegNext(pins.ADLoDir, false.B) }
      val adFirstHalf = withClock((!clock.asBool).asClock) { RegNext(pins.ADLoOut) }
      val prevAdDriven = RegNext(pins.ADLoDir && adFirstHalfDriven && adFirstHalf === pins.ADLoOut, false.B)
      val prevAd = RegNext(Mux(pins.ADLoDir, pins.ADLoOut, cart.ADLoIn))
      val regAddress = Reg(UInt(16.W))
      val regData = Reg(UInt(8.W))
      val regIdMode = RegInit(false.B)
      val regStep = RegInit(0.U(2.W))     // AA / 55 unlock progress
      val regBankNext = RegInit(false.B)  // next write selects the bank
      // Address latched on the later of /CE and /WE falling.
      when (ce && we && !prevActive) {
        val stable = prevAdDriven && pins.ADLoDir && prevAd === pins.ADLoOut
        regAddress := Mux(stable, pins.ADLoOut, prevAd)
        when (!stable) {
          flashLogger.error(cf"FLASH: address not set up before /WE fell (prev=${prevAd}%x driven=${prevAdDriven} now=${pins.ADLoOut}%x)")
        }
      }
      when (ce && we) {
        regData := Mux(pins.AHiDir, pins.AHiOut, 0xFF.U)
      }
      // Command processed when the write ends (earlier of /CE and /WE rising).
      when (prevActive && !(ce && we)) {
        val a = regAddress
        val d = regData
        flashLogger.debug(cf"FLASH write addr=${a}%x data=${d}%x step=${regStep} id=${regIdMode}")
        regStep := 0.U
        when (regBankNext) {
          regBankNext := false.B
        } .elsewhen (d === 0xF0.U) {
          regIdMode := false.B
        } .elsewhen (regStep === 0.U && a === 0x5555.U && d === 0xAA.U) {
          regStep := 1.U
        } .elsewhen (regStep === 1.U && a === 0x2AAA.U && d === 0x55.U) {
          regStep := 2.U
        } .elsewhen (regStep === 2.U && a === 0x5555.U) {
          when (d === 0x90.U) { regIdMode := true.B }
          when (d === 0xB0.U) { regBankNext := true.B }
        }
      }
      // Reads: like an FPGA-emulated Flash (e.g. EZ-Flash Omega), the address is latched when the read
      // starts (later of /CE and /OE falling) and must already be stable in the previous cycle.
      val readActive = ce && oe
      val prevReadActive = RegNext(readActive, false.B)
      val regReadAddress = Reg(UInt(16.W))
      val readAddress = WireDefault(regReadAddress)
      when (readActive && !prevReadActive) {
        val stable = prevAdDriven && pins.ADLoDir && prevAd === pins.ADLoOut
        readAddress := Mux(stable, pins.ADLoOut, prevAd)
        when (!stable) {
          flashLogger.error(cf"FLASH: read address not set up before /CE,/OE fell (prev=${prevAd}%x driven=${prevAdDriven} now=${pins.ADLoOut}%x)")
        }
      }
      regReadAddress := readAddress
      val flashData = Mux(regIdMode, Mux(readAddress === 0.U, 0xC2.U, Mux(readAddress === 1.U, 0x09.U, 0x00.U)), 0xFF.U)
      if (busHold) {
        // Level held on A16-23: whatever was last driven (by the FPGA, or by the cart while reading).
        val regHeld = RegInit(0.U(8.W))
        val busValue = Mux(pins.AHiDir, pins.AHiOut, Mux(readActive, flashData & regHeld, regHeld))
        regHeld := busValue
        when (readActive) {
          cart.AHiIn := flashData & regHeld
        }
      } else {
        when (readActive) {
          cart.AHiIn := flashData
        }
      }
    }
  }

  // Sim-only check: ROM data completed by the cartridge controller must match the ROM image
  // (skipping out-of-bounds reads and addresses that may hit emulated peripherals).
  {
    import chisel3.util.experimental.BoringUtils
    val done = BoringUtils.bore(gba.cart.isRequestDone)
    val data = BoringUtils.bore(gba.cart.io.busTargetRom.dataRead)
    val address = BoringUtils.bore(gba.cart.currentAddress)
    val isWrite = BoringUtils.bore(gba.cart.currentIsWrite)
    val port = BoringUtils.bore(gba.cart.currentRequestPort)
    val check = io.enable && done && !isWrite && Cat(address, 0.U(1.W)) <= io.emuCartRomSize &&
      address(23, 7) =/= 0.U && !port(2)
    val expected = cartRom.read(address, check)
    val regCheck = RegNext(check, false.B)
    val regData = RegNext(data)
    val regAddress = RegNext(address)
    when (regCheck && expected =/= regData) {
      printf(cf"ROMCHECK mismatch addr=0x${regAddress << 1}%x got=0x${regData}%x expected=0x${expected}%x\n")
    }
  }

  // Sim-only trace (SIM_HBLANK_TRACE=1): bus requests around H-blank of lines 0x00 and 0x81.
  if (sys.env.get("SIM_HBLANK_TRACE").contains("1")) {
    import chisel3.util.experimental.BoringUtils
    val line = BoringUtils.bore(gba.ppu.scanline)
    val tick = BoringUtils.bore(gba.ppu.tick)
    val inWindow = ((line === 0x00.U || line === 0x81.U) && tick >= 990.U) || ((line === 0x01.U || line === 0x82.U) && tick < 40.U)
    val port = gba.bus.io.initiatorPort
    val mreq = BoringUtils.bore(port.MREQ)
    val addr = BoringUtils.bore(port.ADDR)
    val write = BoringUtils.bore(port.WRITE)
    val clken = BoringUtils.bore(port.CLKEN)
    val irq = BoringUtils.bore(gba.cpu.io.IRQ)
    when (io.enable && inWindow) {
      printf(cf"HBT line=${line}%x tick=${tick} irq=${irq} mreq=${mreq} clken=${clken} wr=${write} addr=${addr}%x\n")
    }
  }

  // Sim-only trace (SIM_PPUREG_TRACE=1): completed writes to the PPU (0x04000000-0x0400005F) and DMA
  // (0x040000B0-0x040000DF) registers
  // with frame, scanline, tick and initiator (arbiter port one-hot: bits 0-3 DMA0-3, bit 4 CPU).
  if (sys.env.get("SIM_PPUREG_TRACE").contains("1")) {
    import chisel3.util.experimental.BoringUtils
    val line = BoringUtils.bore(gba.ppu.scanline)
    val tick = BoringUtils.bore(gba.ppu.tick)
    val accessDone = BoringUtils.bore(gba.bus.accessDone)
    val busy = BoringUtils.bore(gba.bus.regAccessBusy)
    val address = BoringUtils.bore(gba.bus.regAccessAddress)
    val isWrite = BoringUtils.bore(gba.bus.regAccessWrite)
    val size = BoringUtils.bore(gba.bus.regAccessSize)
    val wdata = BoringUtils.bore(gba.bus.requestDataWrite)
    val source = BoringUtils.bore(gba.busArbiter.regRequestSource).asUInt
    val frame = RegInit(0.U(32.W))
    val prevLine = RegNext(line)
    when (io.enable && line === 160.U && prevLine =/= 160.U) {
      frame := frame + 1.U
    }
    when (io.enable && busy && accessDone && isWrite && address(31, 8) === 0x040000.U && (address(7, 0) < 0x60.U || (address(7, 0) >= 0xB0.U && address(7, 0) < 0xE0.U))) {
      printf(cf"PPUREG frame=${frame} line=${line} tick=${tick} src=${source}%b addr=${address}%x size=${size.asUInt} data=${wdata}%x\n")
    }
    // History of the last bus accesses, printed when a PPU register write lands in ticks 4-38 of a visible line.
    val histLen = 160
    val histAddr = Reg(Vec(histLen, UInt(32.W)))
    val histTick = Reg(Vec(histLen, UInt(11.W)))
    val histLine = Reg(Vec(histLen, UInt(8.W)))
    when (io.enable && busy && accessDone) {
      histAddr(0) := address
      histTick(0) := tick
      histLine(0) := line
      for (i <- 1 until histLen) {
        histAddr(i) := histAddr(i - 1)
        histTick(i) := histTick(i - 1)
        histLine(i) := histLine(i - 1)
      }
      when (isWrite && address === 0x04000018.U && line < 160.U && tick >= 4.U && tick < 39.U) {
        for (i <- histLen - 1 to 0 by -1) {
          printf(cf"PPUHIST line=${histLine(i)} tick=${histTick(i)} addr=${histAddr(i)}%x\n")
        }
      }
    }
  }

  // Sim-only check at the system bus: ROM data returned to the CPU/DMA must match the ROM image.
  {
    import chisel3.util.experimental.BoringUtils
    val accessDone = BoringUtils.bore(gba.bus.accessDone)
    val busy = BoringUtils.bore(gba.bus.regAccessBusy)
    val address = BoringUtils.bore(gba.bus.regAccessAddress)
    val isWrite = BoringUtils.bore(gba.bus.regAccessWrite)
    val split = BoringUtils.bore(gba.bus.regAccessSplit)
    val phase = BoringUtils.bore(gba.bus.regAccessSplitPhase)
    val wide = BoringUtils.bore(gba.bus.wideDoneNow)
    val wideData = BoringUtils.bore(gba.bus.wideDataRead)
    val data = BoringUtils.bore(gba.bus.requestDataRead)
    val inRom = address(31, 28) === 0.U && address(27, 25) >= 4.U && address(27, 25) <= 5.U
    val halfAddr = Mux(split && phase === 0.U, address(24, 2) ## 0.U(1.W), address(24, 1))
    val check = io.enable && busy && accessDone && !isWrite && inRom &&
      Cat(halfAddr, 0.U(1.W)) <= io.emuCartRomSize && halfAddr(23, 7) =/= 0.U
    val expected = cartRom.read(halfAddr(23, 0), check)
    val expected2 = cartRom.read(halfAddr(23, 0) + 1.U, check)
    val regCheck = RegNext(check, false.B)
    val regWide = RegNext(wide)
    val regData = RegNext(Mux(wide, wideData, data))
    val regAddress = RegNext(halfAddr)
    val mismatch = Mux(regWide, regData =/= Cat(expected2, expected), regData(15, 0) =/= expected)
    when (regCheck && mismatch) {
      printf(cf"BUSCHECK cycle=${regCycle} mismatch addr=0x${regAddress << 1}%x wide=${regWide} got=0x${regData}%x expected=0x${expected2}%x${expected}%x\n")
    }
  }


  // Link
  // No cable: link port inputs are pulled high.
  gba.io.link.in.si := true.B
  gba.io.link.in.so := true.B
  gba.io.link.in.sc := true.B
  gba.io.link.in.sd := true.B
}
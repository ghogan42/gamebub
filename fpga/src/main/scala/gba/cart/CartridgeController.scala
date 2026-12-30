package gba.cart

import chisel3._
import chisel3.util._
import gba.cart.CartridgeController.State
import gba.{MmioMap, MmioTarget}
import gba.mem.TargetInterface
import lib.log.Logger

object CartridgeController {
  object State extends ChiselEnum {
    val Idle = Value
    /// nCS goes low
    ///   Non-Seq: Can be extended by wait state
    val RomStage0 = Value
    /// nCS still low, nRD/nWR goes low (WS
    ///   Non-Seq: Can be extended by wait state
    ///       Seq: Can be extended by wait state
    val RomStage1 = Value
    /// nRD/nWR goes high
    ///  * if there's a request:
    //       start it (nextState: Rom1), keep nCS low.
    ///  * if no request, nCS goes high too
    val RomStage2 = Value

    /// nCS2 goes low
    /// ADDR put on bus
    /// For write, DATA put on bus
    /// On the *falling edge*: nRD/nRW goes low
    val RamStage0 = Value
    /// nCS2, nRD/nWR still low
    /// Can be extended by wait state
    val RamStage1 = Value
    /// nRD/nRW goes high
    ///  * if there's a request:
    ///      start it (next state: Rom0), keep nCS2 low
    ///  * if no request: on the *falling edge* nCS2 goes high.
    val RamStage2 = Value
  }
}

class WaitstateControl extends Bundle {
  // Cartridge type (read-only): false for GBA, true for CGB
  val isCgbCart = Bool()
  // Enable prefetch buffer
  // TODO: implement
  val prefetch = Bool()
  val _unused = UInt(1.W)
  // Phi clock output (Disable, 4 MHz, 8 MHz, 16 MHz)
  val phi = UInt(2.W)
  // ROM 2 wait states (sequential): 8, 1
  val ws2Next = UInt(1.W)
  // ROM 2 wait states (non-sequential): 4, 3, 2, 8
  val ws2First = UInt(2.W)
  // ROM 1 wait states (sequential): 4, 1
  val ws1Next = UInt(1.W)
  // ROM 1 wait states (non-sequential): 4, 3, 2, 8
  val ws1First = UInt(2.W)
  // ROM 0 wait states (sequential): 2, 1
  val ws0Next = UInt(1.W)
  // ROM 0 wait states (non-sequential): 4, 3, 2, 8
  val ws0First = UInt(2.W)
  // SRAM wait states: 4, 3, 2, 8
  val sram = UInt(2.W)
}

/*
 * Module that interacts with the physical cartridge bus.
 *
 * Handles control signals, wait states, bursts, etc.
 */
class CartridgeController extends Module {
  val io = IO(new Bundle {
    val enable = Input(Bool())

    /// Cartridge interface
    val cartridge = new CartridgeInterface

    // MMIO interface for WAITCNT (cartridge waitstate control and prefetch buffer)
    val mmio = new MmioTarget()
    val prefetchEnabled = Output(Bool())
    val abortRequest = Input(Bool())

    // Memory bus target interfaces
    // The ROM interface is from the prefetch controller, and is halfword addressed.
    val busTargetRom = new TargetInterface(16.W)
    val busTargetRomRegion = Input(Vec(3, Bool()))
    val busTargetRam = new TargetInterface(8.W)

    /// Whether earlyWriteData has the (word) data of a ROM write already in the cycle of its request,
    /// i.e. for DMA. (The bus only provides write data in the cycle after the request.)
    val earlyWriteValid = Input(Bool())
    val earlyWriteData = Input(UInt(32.W))
  })
  val logger = Logger("cart", enable = io.enable)

  val state = RegInit(State.Idle)
  val regReadData = Reg(UInt(16.W))
  val isRequestDone = WireDefault(false.B)
  val regWaitControl = RegInit(0.U.asTypeOf(new WaitstateControl))
  val waitRomFirst = Seq(regWaitControl.ws0First, regWaitControl.ws1First, regWaitControl.ws2First)
  val waitRomNext = Seq(regWaitControl.ws0Next, regWaitControl.ws1Next, regWaitControl.ws2Next)

  io.mmio <> MmioMap(
    // WAITCNT
    // TODO make sure Cartridge type always reads as 0
    0x204 -> MmioMap.Entry.rw(regWaitControl),
  )
  io.prefetchEnabled := regWaitControl.prefetch

  // Default target bus state
  io.busTargetRom.done := isRequestDone
  io.busTargetRom.dataRead := regReadData
  io.busTargetRam.done := false.B
  io.busTargetRam.dataRead := regReadData

  // Control signals come directly from registers to avoid glitches.
  val reg_nCS = RegInit(1.U(1.W))
  val next_nCS = WireDefault(reg_nCS)
  reg_nCS := next_nCS
  val reg_nRD = RegInit(1.U(1.W))
  val next_nRD = WireDefault(reg_nRD)
  reg_nRD := next_nRD
  val reg_nWR = RegInit(1.U(1.W))
  val reg_nCS2 = RegInit(1.U(1.W))

  // Physical cartridge pins. Everything comes straight from a register that drives only its pin, so
  // that it can be placed in the I/O block: no glitches, and no dependence on placement and routing.
  // The address and write data are registered at the end of the cycle in which they are requested.
  // nCS, nCS2 and nWR change half a cycle later (falling edge), so that the address is stable around
  // the falling edge of nCS / nCS2, and the write data around both edges of nWR. nRD doesn't have the
  // extra half cycle, because read data is sampled on the same clock edge that raises it.
  // EXPERIMENTAL: when a new burst starts right as another one ends (immediateRomStart), nCS is high
  // for the first half of the first address cycle, and then falls to latch the new address. Reads with
  // more than 3 waits have two address cycles, and nCS only falls in the middle of the second one.
  // That needs a DDR output register (outside this module): the request arrives too late in the cycle
  // to act on it at the falling clock edge.
  val physical = !io.cartridge.isEmulated
  val pinADLo = Reg(UInt(16.W))
  val pinAHi = Reg(UInt(8.W))
  val pinADLoDir = RegInit(false.B)
  val pinAHiDir = RegInit(false.B)
  val pin_nRD = RegInit(1.U(1.W))
  pin_nRD := next_nRD | io.cartridge.isEmulated
  val fallingClock = (!clock.asBool).asClock
  val pulse_nCS = WireDefault(false.B)
  // Whether nCS stays high for another cycle, although reg_nCS is low.
  val nextHold_nCS = WireDefault(false.B)
  val hold_nCS = RegNext(nextHold_nCS, false.B)
  when (!io.enable) { nextHold_nCS := hold_nCS }
  val pin_nCS2 = withClock(fallingClock) { RegNext(reg_nCS2 | io.cartridge.isEmulated, 1.U(1.W)) }
  val pin_nWR = withClock(fallingClock) { RegNext(reg_nWR | io.cartridge.isEmulated, 1.U(1.W)) }
  io.cartridge.pins.nCSFirstHalf := reg_nCS === 1.U || hold_nCS || pulse_nCS || io.cartridge.isEmulated
  io.cartridge.pins.nCSSecondHalf := next_nCS === 1.U || nextHold_nCS || io.cartridge.isEmulated
  io.cartridge.pins.nCS2 := pin_nCS2
  io.cartridge.pins.nRD := pin_nRD
  io.cartridge.pins.nWR := pin_nWR
  io.cartridge.pins.ADLoOut := pinADLo
  io.cartridge.pins.ADLoDir := pinADLoDir
  io.cartridge.pins.AHiOut := pinAHi
  io.cartridge.pins.AHiDir := pinAHiDir

  // Cartridge port
  io.cartridge.phi := 0.U  // TODO
  io.cartridge.nWR := reg_nWR
  io.cartridge.nRD := reg_nRD
  io.cartridge.nCS := reg_nCS
  io.cartridge.ADLoOut := DontCare
  io.cartridge.ADLoDir := 0.U
  io.cartridge.AHiOut := DontCare
  io.cartridge.AHiDir := 0.U
  io.cartridge.nCS2 := reg_nCS2
  io.cartridge.reqStart := false.B
  io.cartridge.reqRom := DontCare
  io.cartridge.reqAddress := DontCare
  io.cartridge.reqWrite := DontCare
  io.cartridge.reqEnd := false.B

  // TODO: romRequestAddress shouldn't combinatorially depend on `io.enable`, makes it hard to avoid cycles with stall

  // ROM targets
  val romRequests = io.busTargetRomRegion
  val hasRomRequest = io.busTargetRom.request
  val romRequestAddress = io.busTargetRom.address
  val romRequestWrite = io.busTargetRom.write
  val romRequestDataWrite = io.busTargetRom.dataWrite
  val romRequestSequential = io.busTargetRom.sequential
  val romRequestNextSequential = io.busTargetRom.nextSeq
  val ramTarget = io.busTargetRam
  val currentRequestPort = Reg(UInt(3.W))
  val currentAddress = Reg(UInt(24.W))
  val currentIsWrite = Reg(Bool())
  val waitCounter = Reg(UInt(3.W))
  val romAddressAtPageEnd = currentAddress(15, 0).andR  // All 1s, highest address at page end
  val doLatchReadData = Reg(Bool())


  // New requests (not burst continuations) can be accepted when idle or at the end of a burst.
  // We can do back-to-back ROM requests (and RAM requests), as long as nCS has been raised high.
  val endRomBurst = WireDefault(false.B)
  val endRamBurst = WireDefault(false.B)
  // A non-sequential ROM request needs nCS to have gone high first (the cart latches the address on its
  // falling edge). When it ends a burst that kept nCS low (e.g. a prefetch burst), it still starts
  // immediately, like on hardware: an emulated cartridge takes the address from reqStart, and a
  // physical one gets a short nCS pulse (pulse_nCS). Except for addresses that may hit an emulated
  // peripheral (EEPROM in region 2, GPIO in the first 256 bytes) the cartridge has, which rely on
  // reg_nCS going high.
  val romPeripheralPossible = (romRequests(2) && io.cartridge.emuHasEeprom) ||
    (romRequestAddress(23, 7) === 0.U && io.cartridge.emuHasGpio)
  // Except when the aborted access (e.g. a prefetch fetch) is in its last wait cycle, i.e. would complete
  // next cycle: then the new access starts a cycle later, as on hardware (mGBA suite timing tests; cf.
  // NanoBoyAdvance's prefetch model).
  val abortingLastCycle = state === State.RomStage1 && waitCounter === 0.U
  val immediateRomStart = hasRomRequest && reg_nCS === 0.U && (endRomBurst || (io.abortRequest && !abortingLastCycle)) &&
    !romPeripheralPossible
  pulse_nCS := io.enable && immediateRomStart
  val initialRomWait = Mux1H(romRequests, waitRomFirst)
  // Extra cycles in RomStage0. Emulated: 0 if total waits is 2, otherwise 1.
  // Physical accesses at the common 3-wait setting: a single address cycle (nCS falls in the middle),
  // then nRD low for 2 cycles, or the write data on the bus and nWR low for 2 cycles starting half a
  // cycle later (see RomStage0). At 2 waits they still take an extra cycle.
  val initialRomCounter = Mux(physical,
    Mux(initialRomWait === 1.U, 0.U, 1.U),
    Mux(initialRomWait === 2.U, 0.U, 1.U))
  when (state === State.Idle || endRomBurst || endRamBurst || immediateRomStart) {
    when (hasRomRequest && (reg_nCS === 1.U || immediateRomStart)) {
      logger.debug(cf"Start Rom(${romRequests.asUInt}%b) request addr=${romRequestAddress << 1}%x wr=$romRequestWrite")
      io.cartridge.ADLoOut := romRequestAddress(15, 0)
      io.cartridge.ADLoDir := true.B
      io.cartridge.AHiOut := romRequestAddress(23, 16)
      io.cartridge.AHiDir := true.B

      io.cartridge.reqStart := true.B
      io.cartridge.reqRom := true.B
      io.cartridge.reqAddress := romRequestAddress
      io.cartridge.reqWrite := romRequestWrite

      when (io.enable) {
        state := State.RomStage0
        next_nCS := 0.U
        currentAddress := romRequestAddress
        currentIsWrite := romRequestWrite
        currentRequestPort := romRequests.asUInt

        pinADLo := romRequestAddress(15, 0)
        pinADLoDir := physical
        pinAHi := romRequestAddress(23, 16)
        pinAHiDir := physical

        waitCounter := initialRomCounter
      }
    } .elsewhen (ramTarget.request && reg_nCS2 === 1.U) {
      logger.debug(cf"Start Ram request addr=${ramTarget.address(15, 0)}%x wr=${ramTarget.write}")

      // Note: we don't signal emuCart write until we have the write data, in RamStage0
      when (io.enable) {
        state := State.RamStage0
        reg_nCS2 := 0.U
        // XXX: nRD/nWR are supposed to go low on the *falling* edge of the next cycle
        when (ramTarget.write) {
          reg_nWR := !io.cartridge.isEmulated
        } .otherwise {
          next_nRD := !io.cartridge.isEmulated
        }
        currentAddress := ramTarget.address
        currentIsWrite := ramTarget.write
        pinADLo := ramTarget.address(15, 0)
        pinADLoDir := physical
        pinAHiDir := false.B
      }
    } .otherwise {
      when (io.enable) {
        state := State.Idle
      }
    }
  }

  switch (state) {
    is (State.RomStage0) {
      io.cartridge.ADLoOut := currentAddress(15, 0)
      io.cartridge.ADLoDir := true.B
      io.cartridge.AHiOut := currentAddress(23, 16)
      io.cartridge.AHiDir := true.B

      val wait = Mux1H(currentRequestPort, waitRomFirst)
      val physicalWrite = currentIsWrite && physical
      when (currentIsWrite && waitCounter === 0.U && (wait =/= 2.U || physicalWrite)) {
        // If this is the second cycle of a two cycle initial wait, set WDATA output.
        io.cartridge.ADLoDir := true.B
        io.cartridge.ADLoOut := romRequestDataWrite
      }

      when (io.enable) {
        waitCounter := waitCounter - 1.U
        when (currentIsWrite) {
          // Replaces the address after nCS has latched it, and stays until the next request.
          pinADLo := romRequestDataWrite
          pinADLoDir := physical
        }
        when (waitCounter === 0.U) {
          state := State.RomStage1
          // Physical cartridge reads at the common 3-wait setting: 1 address cycle, then nRD low for 2
          // cycles. Same total as on a GBA.
          // Physical cartridge writes: the data is on the bus half a cycle before nWR falls (e.g.
          // EZ-Flash Omega needs it set up), then nWR is low for at least 2 cycles (a 1 cycle pulse is
          // too short for some carts, e.g. a bootleg Emerald's ROM-area writes), and the data stays for
          // half a cycle after nWR rises.
          val longReadStrobe = physical && !currentIsWrite && wait === 1.U
          waitCounter := Mux(longReadStrobe, 1.U,
            Mux(physicalWrite, VecInit(1.U, 1.U, 1.U, 5.U)(wait), VecInit(1.U, 0.U, 0.U, 5.U)(wait)))
          when (currentIsWrite) {
            reg_nWR := 0.U
          } .otherwise {
            next_nRD := 0.U
            pinADLoDir := false.B
          }
        }
      }
    }
    is (State.RomStage1) {
      when (currentIsWrite) {
        io.cartridge.ADLoDir := true.B
        io.cartridge.ADLoOut := romRequestDataWrite
      } .otherwise {
        io.cartridge.ADLoDir := false.B
      }
      io.cartridge.AHiOut := currentAddress(23, 16)
      io.cartridge.AHiDir := true.B

      when (io.enable) {
        waitCounter := waitCounter - 1.U
        when (waitCounter === 0.U) {
          state := State.RomStage2
          regReadData := io.cartridge.ADLoIn
          next_nRD := 1.U
          reg_nWR := 1.U
          doLatchReadData := true.B

          when (!romRequestNextSequential || romAddressAtPageEnd) {
            // The request is definitely not being continued with a burst, put nCS back high
            next_nCS := 1.U
          }
        }
      }
    }
    is (State.RomStage2) {
      when (io.cartridge.isEmulated && doLatchReadData) {
        io.busTargetRom.dataRead := io.cartridge.ADLoIn
        io.cartridge.reqEnd := true.B

        when (io.enable) {
          regReadData := io.cartridge.ADLoIn
          doLatchReadData := false.B
        }
      }
      isRequestDone := true.B

      when (reg_nCS === 1.U) {
        // Bus doesn't have a sequential request (for any target). End burst.
        endRomBurst := true.B
      } .elsewhen (hasRomRequest && romRequestSequential) {
        // Starting a new, sequential request, nCS was kept low.
        io.cartridge.reqStart := true.B
        io.cartridge.reqRom := true.B
        io.cartridge.reqAddress := romRequestAddress
        io.cartridge.reqWrite := romRequestWrite

        when (io.enable) {
          state := State.RomStage1
          when (romRequestWrite) {
            reg_nWR := 0.U
          } .otherwise {
            next_nRD := 0.U
            // A DMA from ROM to ROM reads right after a write.
            pinADLoDir := false.B
          }
          currentAddress := romRequestAddress
          currentIsWrite := romRequestWrite

          val wait = Mux1H(currentRequestPort, waitRomNext)
          when (wait === 1.U) {
            waitCounter := 0.U  // 1 wait state
          } .otherwise {
            waitCounter := Mux1H(currentRequestPort, Seq(1.U, 3.U, 7.U))
          }
          when (physical && romRequestWrite) {
            when (io.earlyWriteValid) {
              // Data on the bus now, half a cycle before nWR falls.
              pinADLo := Mux(romRequestAddress(0), io.earlyWriteData(31, 16), io.earlyWriteData(15, 0))
              pinADLoDir := true.B
            } .otherwise {
              // The write data only arrives in the next cycle, and has to be on the bus before nWR
              // falls: go through the data cycle again (nCS stays low, so the address isn't latched).
              state := State.RomStage0
              waitCounter := 1.U
              reg_nWR := 1.U
            }
          }
        }
      } .elsewhen (!romRequestNextSequential || (hasRomRequest && !romRequestSequential)) {
        // Time to end the request
        endRomBurst := true.B
        when (io.enable) {
          next_nCS := 1.U
        }
      } .otherwise {
        // Still in a burst (keep nCS high), but haven't yet received a request.
      }
    }
    is (State.RamStage0) {
      // Now that we have write data, signal the access.
      // TODO: Note that reqStart will be asserted for multiple cycles if io.enable is false
      io.cartridge.reqStart := true.B
      io.cartridge.reqRom := false.B
      io.cartridge.reqAddress := currentAddress(15, 0)
      io.cartridge.reqWrite := currentIsWrite

      io.cartridge.ADLoOut := currentAddress(15, 0)
      io.cartridge.ADLoDir := true.B
      when (currentIsWrite) {
        io.cartridge.AHiDir := true.B
        io.cartridge.AHiOut := ramTarget.dataWrite
      }

      when (io.enable) {
        state := State.RamStage1
        waitCounter := VecInit(2.U, 1.U, 0.U, 6.U)(regWaitControl.sram)
        // Physical cartridges: a Flash chip latches the address when nWR falls, so drive A0-15 for
        // this whole cycle first, then the data, and then pull nWR low (half a cycle after the data).
        when (currentIsWrite && physical) {
          reg_nWR := 0.U
          pinAHi := ramTarget.dataWrite
          pinAHiDir := true.B
        }
        // nRD must fall after nCS2: some carts latch the address of a Flash ID read when nRD falls
        // with nCS2 already low, and return the previous ID byte if both fall together.
        when (!currentIsWrite && physical) {
          next_nRD := 0.U
        }
      }
    }
    is (State.RamStage1) {
      io.cartridge.ADLoOut := currentAddress(15, 0)
      io.cartridge.ADLoDir := true.B
      when (currentIsWrite) {
        io.cartridge.AHiDir := true.B
        io.cartridge.AHiOut := ramTarget.dataWrite
      }

      io.cartridge.reqEnd := waitCounter === 0.U
      when (io.enable) {
        waitCounter := waitCounter - 1.U
        // Physical cartridges: end the write pulse one cycle early, so the address and data stay
        // driven after nWR rises (Flash latches data on the rising edge).
        when (currentIsWrite && physical && waitCounter === 1.U) {
          reg_nWR := 1.U
        }
        when (waitCounter === 0.U) {
          state := State.RamStage2
          regReadData := io.cartridge.AHiIn
          reg_nWR := 1.U
          next_nRD := 1.U
          // XXX: nCS2 should go back high on the *falling* edge of the next cycle
          // TODO: use requestSplitForceNextSequential to determine if nCS2 goes back high
          reg_nCS2 := 1.U
        }
      }
    }
    is (State.RamStage2) {
      ramTarget.done := true.B
      // nRD/NRW went back high
      when (ramTarget.request && ramTarget.sequential) {
        logger.debug(cf"Continue ram request")
        // Starting a new "sequential" request -- nCS2 stays low
        // XXX: in a burst, the next ADDR is put on the bus in the *falling* edge of this cycle
        // ... but we don't do that here. It's probably fine to just put it on the next rising
        // edge, because that's the timing of the first request in a burst anyway.

        when (io.enable) {
          state := State.RamStage0
          when (ramTarget.write) {
            reg_nWR := !io.cartridge.isEmulated
          } .otherwise {
            next_nRD := !io.cartridge.isEmulated
          }
          currentAddress := ramTarget.address
          currentIsWrite := ramTarget.write
          pinADLo := ramTarget.address(15, 0)
          pinADLoDir := physical
          pinAHiDir := false.B
        }
      } .otherwise {
        // Not getting another request this cycle, end burst.

        logger.debug(cf"End ram request")
        endRamBurst := true.B
      }
    }
  }

  // When a request is aborted, immediately move to idle state (and adjust signals).
  // It is assumed that the requester will ignore any data returned.
  when (io.enable && io.abortRequest) {
    state := State.Idle
    next_nCS := 1.U
    reg_nCS2 := 1.U
    next_nRD := 1.U
    reg_nWR := 1.U
  }
  when (immediateRomStart) {
    // Same as starting a request from idle (above), overriding the ended/aborted burst's updates.
    io.cartridge.reqStart := true.B
    io.cartridge.reqRom := true.B
    io.cartridge.reqAddress := romRequestAddress
    io.cartridge.reqWrite := romRequestWrite
    when (io.enable) {
      state := State.RomStage0
      next_nCS := 0.U
      currentAddress := romRequestAddress
      currentIsWrite := romRequestWrite
      currentRequestPort := romRequests.asUInt
      waitCounter := initialRomCounter
      nextHold_nCS := physical && !romRequestWrite && (initialRomWait === 0.U || initialRomWait === 3.U)
      pinADLo := romRequestAddress(15, 0)
      pinADLoDir := physical
      pinAHi := romRequestAddress(23, 16)
      pinAHiDir := physical
    }
  }
}

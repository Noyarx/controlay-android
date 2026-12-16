package com.arounre.controlay.data.serialization

import com.arounre.controlay.data.model.ControllerState
import org.junit.Assert.assertEquals
import org.junit.Test

class RelaySerializerTest {

    private val serializer = RelaySerializer()

    @Test
    fun statePacketKeepsFifteenByteLayout() {
        val packet = serializer.serializeState(ControllerState(slotId = 2))

        assertEquals(15, packet.size)
        assertEquals(PacketConfig.PACKET_TYPE_STATE, packet[0])
        assertEquals(2.toByte(), packet[1])
    }

    @Test
    fun baseStateBytesAreUnchangedByTouchpadFlag() {
        val state = ControllerState(
            slotId = 1,
            buttonsMask = 0x1234,
            leftTrigger = 1f,
            rightTrigger = 0.5f,
            stickX = 0.5f,
            stickY = -0.5f,
            stickZ = 0f,
            stickRZ = 0f
        )

        val released = serializer.serializeState(state).copyOf()
        val held = serializer.serializeState(state.copy(touchpadClick = true)).copyOf()

        assertEquals(0x34.toByte(), released[2])
        assertEquals(0x12.toByte(), released[3])
        assertEquals((-1).toByte(), released[4])
        assertEquals(127.toByte(), released[5])

        assertEquals(released.copyOfRange(0, 14).toList(), held.copyOfRange(0, 14).toList())
    }

    @Test
    fun touchpadFlagIsClearWhenNotHeld() {
        val packet = serializer.serializeState(ControllerState(touchpadClick = false))

        assertEquals(0.toByte(), packet[PacketConfig.STATE_TOUCHPAD_FLAG_OFFSET])
    }

    @Test
    fun touchpadFlagIsSetWhenHeld() {
        val packet = serializer.serializeState(ControllerState(touchpadClick = true))

        assertEquals(
            PacketConfig.TOUCHPAD_FLAG_CLICK,
            packet[PacketConfig.STATE_TOUCHPAD_FLAG_OFFSET]
        )
        assertEquals(0x01.toByte(), packet[14])
    }
}

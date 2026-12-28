package cn.solarmoon.spark_core.sound;

import cn.solarmoon.spark_core.sound.payload.SpreadingSoundPayload;
import io.netty.buffer.Unpooled;
import net.minecraft.SharedConstants;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.Bootstrap;
import net.minecraft.sounds.SoundEvent;
import net.minecraft.sounds.SoundSource;
import net.minecraft.world.phys.Vec3;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class SoundSourcePointTest {
    @BeforeAll
    static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @Test
    void movingSourceSamplesNewMediumWithoutRetimingInFlightWaves() {
        var source = new ISoundSpreader() {
            int location = 1;
            @Override public net.minecraft.world.level.Level getLevel() { throw new AssertionError(); }
            @Override public Vec3 getPosition(UUID id) { return new Vec3(location, 0, 0); }
            @Override public float getSoundSpeed(UUID id) { return 100f * location; }
        };
        UUID id = UUID.randomUUID();
        var air = SoundSourcePoint.capture(source, id);
        source.location = 2;
        var water = SoundSourcePoint.capture(source, id);
        air.tick();
        water.tick();
        assertEquals(5f, air.getSpreadDistance());
        assertEquals(10f, water.getSpreadDistance());
        assertEquals(1, air.getPosition().x);
        assertEquals(2, water.getPosition().x);
    }

    @Test
    void propagationAndDopplerUseTheSpeedAtEmission() {
        Vec3 listener = new Vec3(10, 0, 0);
        var slow = new SoundSourcePoint(Vec3.ZERO, Vec3.ZERO, 1, 1, 50);
        var fast = new SoundSourcePoint(Vec3.ZERO, Vec3.ZERO, 1, 1, 200);
        slow.tick();
        fast.tick();
        assertFalse(slow.hasReachedListener(listener));
        assertTrue(fast.hasReachedListener(listener));
        assertEquals(1.2f, slow.dopplerFactor(10), 1e-6f);
        assertEquals(0.95f, fast.dopplerFactor(-10), 1e-6f);
        var copy = slow.copy();
        slow.tick();
        assertEquals(2.5f, copy.getSpreadDistance());
        copy.tick();
        assertEquals(slow.getSpreadDistance(), copy.getSpreadDistance());
        slow.tick();
        assertFalse(slow.hasReachedListener(listener));
        slow.tick();
        assertTrue(slow.hasReachedListener(listener));
    }

    @Test
    void legacyAndInvalidInputsUseTheDefault() {
        assertEquals(100f, new SoundSourcePoint(Vec3.ZERO, Vec3.ZERO, 1, 1).getSoundSpeed());
        for (float invalid : new float[]{0, -1, Float.NaN, Float.POSITIVE_INFINITY}) {
            var point = new SoundSourcePoint(Vec3.ZERO, Vec3.ZERO, 1, 1, invalid);
            point.tick();
            assertEquals(5f, point.getSpreadDistance());
        }
    }

    @Test
    void fixedWavePacketSeparatesSourceVelocityAndSoundSpeed() {
        var event = SoundEvent.createFixedRangeEvent(new ResourceLocation("minecraft", "test"), 80);
        var packet = new SpreadingSoundPayload(UUID.randomUUID(), event, SoundSource.BLOCKS,
                new Vec3(3, 4, 5), new Vec3(8, -9, 10), .75f, .9f, 2, 5, true, 113.43f);
        var wire = new FriendlyByteBuf(Unpooled.buffer());
        try {
            packet.encode(wire);
            var actual = SpreadingSoundPayload.decode(wire);
            assertEquals(packet.soundSpeed(), actual.soundSpeed());
            assertEquals(packet.velocity(), actual.velocity());
            assertEquals(packet.soundEvent().getLocation(), actual.soundEvent().getLocation());
            assertEquals(packet.uuid(), actual.uuid());
            assertEquals(packet.loop(), actual.loop());
            assertFalse(wire.isReadable());
        } finally {
            wire.release();
        }
    }
}

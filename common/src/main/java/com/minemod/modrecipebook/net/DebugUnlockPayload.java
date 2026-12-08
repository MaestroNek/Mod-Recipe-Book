package com.minemod.modrecipebook.net;

import com.minemod.modrecipebook.ModRecipeBook;
import com.minemod.modrecipebook.recipe.ModRecipeUnlocker;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.codec.ByteBufCodecs;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerPlayer;
import dev.architectury.networking.NetworkManager;

import java.util.List;

// stations: JEI catalyst items the client knows about; only the client sees JEI categories.
public record DebugUnlockPayload(byte action, List<ResourceLocation> stations) implements CustomPacketPayload {
    public static final byte DISCOVER = 0;
    public static final byte RESET = 1;
    public static final byte RETHINK = 2;

    public static final Type<DebugUnlockPayload> TYPE = new Type<>(
            ResourceLocation.fromNamespaceAndPath(ModRecipeBook.MODID, "debug_unlock"));

    private static final StreamCodec<io.netty.buffer.ByteBuf, List<ResourceLocation>> IDS =
            ResourceLocation.STREAM_CODEC.apply(ByteBufCodecs.list(4096));

    public static final StreamCodec<RegistryFriendlyByteBuf, DebugUnlockPayload> STREAM_CODEC = StreamCodec.of(
            (buf, payload) -> {
                buf.writeByte(payload.action);
                IDS.encode(buf, payload.stations);
            },
            buf -> new DebugUnlockPayload(buf.readByte(), IDS.decode(buf))
    );

    public DebugUnlockPayload(byte action) {
        this(action, List.of());
    }

    @Override
    public Type<? extends CustomPacketPayload> type() {
        return TYPE;
    }

    public static void handle(DebugUnlockPayload payload, NetworkManager.PacketContext context) {
        context.queue(() -> {
            if (context.getPlayer() instanceof ServerPlayer player) {
                ModRecipeUnlocker.debug(player, payload.action, payload.stations);
            }
        });
    }
}

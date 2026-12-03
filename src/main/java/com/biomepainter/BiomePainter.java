package com.biomepainter;

import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.context.CommandContext;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.minecraft.commands.CommandBuildContext;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.commands.arguments.ResourceArgument;
import net.minecraft.commands.arguments.coordinates.BlockPosArgument;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.HolderSet;
import net.minecraft.core.registries.Registries;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.levelgen.GenerationStep;
import net.minecraft.world.level.levelgen.placement.PlacedFeature;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * /area pos1 | pos2 | pos        -> define/mostra a selecao
 * /biome set <bioma>              -> troca o bioma da area (coluna inteira) e gera a vegetacao do bioma
 */
public class BiomePainter implements ModInitializer {

    private record Selection(BlockPos p1, BlockPos p2) {
        Selection withP1(BlockPos p) { return new Selection(p, p2); }
        Selection withP2(BlockPos p) { return new Selection(p1, p); }
        boolean complete() { return p1 != null && p2 != null; }
        int minX() { return Math.min(p1.getX(), p2.getX()); }
        int maxX() { return Math.max(p1.getX(), p2.getX()); }
        int minZ() { return Math.min(p1.getZ(), p2.getZ()); }
        int maxZ() { return Math.max(p1.getZ(), p2.getZ()); }
    }

    private static final Map<UUID, Selection> SELECTIONS = new HashMap<>();

    @Override
    public void onInitialize() {
        CommandRegistrationCallback.EVENT.register((dispatcher, buildContext, environment) ->
                register(dispatcher, buildContext));
    }

    private static void register(CommandDispatcher<CommandSourceStack> d, CommandBuildContext ctx) {
        d.register(Commands.literal("area")
                .requires(Commands.hasPermission(Commands.LEVEL_GAMEMASTERS))
                .then(Commands.literal("pos1")
                        .executes(c -> setPos(c, true, playerPos(c)))
                        .then(Commands.argument("pos", BlockPosArgument.blockPos())
                                .executes(c -> setPos(c, true, BlockPosArgument.getBlockPos(c, "pos")))))
                .then(Commands.literal("pos2")
                        .executes(c -> setPos(c, false, playerPos(c)))
                        .then(Commands.argument("pos", BlockPosArgument.blockPos())
                                .executes(c -> setPos(c, false, BlockPosArgument.getBlockPos(c, "pos")))))
                .then(Commands.literal("pos").executes(BiomePainter::showPos)));

        d.register(Commands.literal("biome")
                .requires(Commands.hasPermission(Commands.LEVEL_GAMEMASTERS))
                .then(Commands.literal("set")
                        .then(Commands.argument("biome", ResourceArgument.resource(ctx, Registries.BIOME))
                                .executes(c -> setBiome(c,
                                        ResourceArgument.getResource(c, "biome", Registries.BIOME), true))
                                .then(Commands.literal("nofeatures")
                                        .executes(c -> setBiome(c,
                                                ResourceArgument.getResource(c, "biome", Registries.BIOME), false))))));

        // /biome atualizar (ou /biome update): mantem o bioma de cada lugar e so gera de novo
        // a vegetacao/plantas que o bioma tem na versao atual do jogo.
        for (String name : new String[]{"atualizar", "update"}) {
            d.register(Commands.literal("biome")
                    .requires(Commands.hasPermission(Commands.LEVEL_GAMEMASTERS))
                    .then(Commands.literal(name).executes(c -> { try { return updateBiome(c); } catch (com.mojang.brigadier.exceptions.CommandSyntaxException e) { throw e; } catch (Throwable t) { return report(c, t); } })));
        }
    }

    private static int updateBiome(CommandContext<CommandSourceStack> c)
            throws com.mojang.brigadier.exceptions.CommandSyntaxException {
        CommandSourceStack src = c.getSource();
        ServerPlayer player = src.getPlayerOrException();
        Selection s = SELECTIONS.get(player.getUUID());
        if (s == null || !s.complete()) {
            src.sendFailure(Component.literal("Defina a area primeiro com /area pos1 e /area pos2."));
            return 0;
        }
        ServerLevel level = src.getLevel();
        int minCX = s.minX() >> 4, maxCX = s.maxX() >> 4, minCZ = s.minZ() >> 4, maxCZ = s.maxZ() >> 4;
        long chunkCount = (long) (maxCX - minCX + 1) * (maxCZ - minCZ + 1);
        if (chunkCount > 4096) {
            src.sendFailure(Component.literal("Area muito grande (max 4096 chunks)."));
            return 0;
        }

        int placed = 0;
        int surfaceY = level.getSeaLevel();
        for (int cx = minCX; cx <= maxCX; cx++) {
            for (int cz = minCZ; cz <= maxCZ; cz++) {
                // descobre quais biomas existem na parte selecionada deste chunk
                java.util.Set<Holder<Biome>> biomes = new java.util.LinkedHashSet<>();
                int x0 = Math.max(s.minX(), cx << 4), x1 = Math.min(s.maxX(), (cx << 4) + 15);
                int z0 = Math.max(s.minZ(), cz << 4), z1 = Math.min(s.maxZ(), (cz << 4) + 15);
                for (int x = x0; x <= x1; x += 4) {
                    for (int z = z0; z <= z1; z += 4) {
                        biomes.add(level.getBiome(new BlockPos(x, surfaceY, z)));
                    }
                }
                for (Holder<Biome> b : biomes) {
                    placed += placeVegetation(level, b.value(), cx, cz);
                }
                level.getChunk(cx, cz).markUnsaved();
            }
        }
        final int fp = placed;
        src.sendSuccess(() -> Component.literal("Area atualizada: " + chunkCount + " chunk(s), "
                + fp + " features de vegetacao geradas."), true);
        return 1;
    }

    /** Gera as features de VEGETAL_DECORATION do bioma num chunk. Retorna quantas colocaram algo. */
    private static int placeVegetation(ServerLevel level, Biome biome, int cx, int cz) {
        RandomSource random = level.getRandom();
        var generator = level.getChunkSource().getGenerator();
        List<HolderSet<PlacedFeature>> steps = biome.getGenerationSettings().features();
        int veg = GenerationStep.Decoration.VEGETAL_DECORATION.ordinal();
        int placed = 0;
        if (veg < steps.size()) {
            BlockPos origin = new ChunkPos(cx, cz).getWorldPosition();
            for (Holder<PlacedFeature> f : steps.get(veg)) {
                if (f.value().place(level, generator, random, origin)) {
                    placed++;
                }
            }
        }
        return placed;
    }

    private static BlockPos playerPos(CommandContext<CommandSourceStack> c) throws com.mojang.brigadier.exceptions.CommandSyntaxException {
        return c.getSource().getPlayerOrException().blockPosition();
    }

    private static int setPos(CommandContext<CommandSourceStack> c, boolean first, BlockPos pos)
            throws com.mojang.brigadier.exceptions.CommandSyntaxException {
        ServerPlayer player = c.getSource().getPlayerOrException();
        Selection cur = SELECTIONS.getOrDefault(player.getUUID(), new Selection(null, null));
        SELECTIONS.put(player.getUUID(), first ? cur.withP1(pos) : cur.withP2(pos));
        c.getSource().sendSuccess(() -> Component.literal(
                "Posicao " + (first ? "1" : "2") + " definida: " + pos.getX() + ", " + pos.getY() + ", " + pos.getZ()), false);
        return 1;
    }

    private static int showPos(CommandContext<CommandSourceStack> c) throws com.mojang.brigadier.exceptions.CommandSyntaxException {
        ServerPlayer player = c.getSource().getPlayerOrException();
        Selection s = SELECTIONS.get(player.getUUID());
        if (s == null || !s.complete()) {
            c.getSource().sendFailure(Component.literal("Selecao incompleta. Use /area pos1 e /area pos2."));
            return 0;
        }
        int sx = s.maxX() - s.minX() + 1, sz = s.maxZ() - s.minZ() + 1;
        c.getSource().sendSuccess(() -> Component.literal(
                "Pos1: " + s.p1().toShortString() + " | Pos2: " + s.p2().toShortString()
                        + " | Tamanho: " + sx + "x" + sz), false);
        return 1;
    }

    private static int setBiome(CommandContext<CommandSourceStack> c, Holder.Reference<Biome> biome, boolean features)
            throws com.mojang.brigadier.exceptions.CommandSyntaxException {
        try {
            return setBiomeImpl(c, biome, features);
        } catch (com.mojang.brigadier.exceptions.CommandSyntaxException e) {
            throw e;
        } catch (Throwable t) {
            return report(c, t);
        }
    }

    private static int report(CommandContext<CommandSourceStack> c, Throwable t) {
        t.printStackTrace();
        StackTraceElement[] st = t.getStackTrace();
        String where = st.length > 0 ? st[0].toString() : "?";
        c.getSource().sendFailure(Component.literal("ERRO: " + t + " @ " + where));
        return 0;
    }

    private static int setBiomeImpl(CommandContext<CommandSourceStack> c, Holder.Reference<Biome> biome, boolean features)
            throws com.mojang.brigadier.exceptions.CommandSyntaxException {
        CommandSourceStack src = c.getSource();
        ServerPlayer player = src.getPlayerOrException();
        Selection s = SELECTIONS.get(player.getUUID());
        if (s == null || !s.complete()) {
            src.sendFailure(Component.literal("Defina a area primeiro com /area pos1 e /area pos2."));
            return 0;
        }

        ServerLevel level = src.getLevel();
        int minX = s.minX(), maxX = s.maxX(), minZ = s.minZ(), maxZ = s.maxZ();

        int minCX = minX >> 4, maxCX = maxX >> 4, minCZ = minZ >> 4, maxCZ = maxZ >> 4;
        long chunkCount = (long) (maxCX - minCX + 1) * (maxCZ - minCZ + 1);
        if (chunkCount > 4096) {
            src.sendFailure(Component.literal("Area muito grande (max 4096 chunks)."));
            return 0;
        }

        // 1) Troca o bioma (coluna inteira, em celulas de 4x4x4 como o jogo armazena)
        List<ChunkAccess> changed = new ArrayList<>();
        for (int cx = minCX; cx <= maxCX; cx++) {
            for (int cz = minCZ; cz <= maxCZ; cz++) {
                LevelChunk chunk = level.getChunk(cx, cz);
                var sections = chunk.getSections();
                for (int si = 0; si < sections.length; si++) {
                    var section = sections[si];
                    for (int lx = 0; lx < 4; lx++) {
                        int bx = (cx << 4) + (lx << 2);
                        for (int lz = 0; lz < 4; lz++) {
                            int bz = (cz << 4) + (lz << 2);
                            // a celula de bioma cobre bx..bx+3; troca se tocar a area
                            if (bx + 3 < minX || bx > maxX || bz + 3 < minZ || bz > maxZ) continue;
                            for (int ly = 0; ly < 4; ly++) {
                                ((net.minecraft.world.level.chunk.PalettedContainer<Holder<Biome>>) section.getBiomes()).set(lx, ly, lz, biome);
                            }
                        }
                    }
                }
                chunk.markUnsaved();
                changed.add(chunk);
            }
        }

        // 2) Gera a vegetacao (arvores, flores, grama...) do bioma novo
        int placed = 0;
        if (features) {
            for (int cx = minCX; cx <= maxCX; cx++) {
                for (int cz = minCZ; cz <= maxCZ; cz++) {
                    placed += placeVegetation(level, biome.value(), cx, cz);
                }
            }
        }

        // 3) Reenvia os chunks para os jogadores verem o bioma novo
        level.getChunkSource().chunkMap.resendBiomesForChunks(changed);

        final int fp = placed;
        src.sendSuccess(() -> Component.literal("Bioma alterado em " + chunkCount + " chunk(s) para "
                + biome.key().identifier() + (features ? " (" + fp + " features de vegetacao)" : "")), true);
        return 1;
    }
}

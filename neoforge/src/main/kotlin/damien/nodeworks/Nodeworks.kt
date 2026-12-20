package damien.nodeworks

import damien.nodeworks.item.NetworkWrenchItem
import damien.nodeworks.network.*
import damien.nodeworks.network.NeoForgeTerminalPackets
import damien.nodeworks.platform.*
import damien.nodeworks.registry.ModBlockEntities
import damien.nodeworks.registry.ModBlocks
import damien.nodeworks.registry.ModItems
import damien.nodeworks.registry.ModScreenHandlers
import damien.nodeworks.screen.*
import damien.nodeworks.screen.ProcessingSetOpenData
import damien.nodeworks.screen.ProcessingSetScreenHandler
import damien.nodeworks.screen.ProcessingStorageOpenData
import damien.nodeworks.screen.ProcessingStorageScreenHandler
import net.minecraft.core.BlockPos
import net.minecraft.core.Registry
import net.minecraft.core.registries.BuiltInRegistries
import net.minecraft.core.registries.Registries
import net.minecraft.resources.Identifier
import net.minecraft.resources.ResourceKey
import net.minecraft.server.level.ServerLevel
import net.neoforged.api.distmarker.Dist
import net.neoforged.bus.api.IEventBus
import net.neoforged.fml.ModContainer
import net.neoforged.fml.common.Mod
import net.neoforged.fml.config.ModConfig
import net.neoforged.fml.event.config.ModConfigEvent
import net.neoforged.fml.loading.FMLEnvironment
import net.neoforged.neoforge.common.NeoForge
import net.neoforged.neoforge.common.extensions.IMenuTypeExtension
import net.neoforged.neoforge.event.entity.player.PlayerEvent
import net.neoforged.neoforge.event.level.block.BreakBlockEvent
import net.neoforged.neoforge.event.tick.ServerTickEvent
import net.neoforged.neoforge.network.event.RegisterPayloadHandlersEvent
import net.neoforged.neoforge.registries.RegisterEvent
import org.slf4j.LoggerFactory

@Mod("nodeworks")
class Nodeworks(modBus: IEventBus, container: ModContainer) {

    companion object {
        const val MOD_ID = "nodeworks"
        private val logger = LoggerFactory.getLogger(MOD_ID)
        var tickCount = 0L
            private set

        // Per-player last-tick map for Diagnostic craft-preview throttling.
        // Touched from the netty payload handler thread and the main thread, so
        // it must be concurrent.
        private val diagnosticPreviewLastTick = java.util.concurrent.ConcurrentHashMap<java.util.UUID, Long>()

        // Per-player throttle for DeviceSettingsPayload, ~10 pkt/sec.
        private val deviceSettingsLastTick = java.util.concurrent.ConcurrentHashMap<java.util.UUID, Long>()
    }

    init {
        // Initialize platform services BEFORE any registration
        PlatformServices.blockEntity = NeoForgeBlockEntityService()
        PlatformServices.menu = NeoForgeMenuService()
        PlatformServices.storage = damien.nodeworks.platform.CompositeStorageService(NeoForgeStorageService())
        PlatformServices.modState = NeoForgeModStateService()
        // The variant hash encodes components through their codecs, which needs the
        // server's registries. Null before the server exists, the hash then falls back.
        damien.nodeworks.script.BufferKey.registryProvider = {
            net.neoforged.neoforge.server.ServerLifecycleHooks.getCurrentServer()?.registryAccess()
        }
        PlatformServices.fakePlayer = damien.nodeworks.platform.NeoForgeFakePlayerService()
        PlatformServices.crafting = damien.nodeworks.platform.NeoForgeCraftingHookService()
        PlatformServices.serverNetworking = NeoForgeServerNetworkingService()
        PlatformServices.coolantRating = damien.nodeworks.registry.NodeworksDataMaps::coolantRating

        // Optional Curios slot for the Portable, a no-op without Curios.
        damien.nodeworks.compat.curios.CuriosCompat.init()

        // Register the server-scoped config. Per-world file at
        // `serverconfig/nodeworks-server.toml` is auto-generated on first load
        // with the in-code defaults. Edit + `/reload` (or restart) to apply.
        container.registerConfig(ModConfig.Type.SERVER, damien.nodeworks.config.NodeworksServerConfig.SPEC)

        // Push spec values into [ServerPolicy] on (re)load so in-flight engines pick
        // up changes on their next tick into Lua. Both `Loading` and `Reloading` fire
        // on the mod event bus; we listen to the parent type to catch either.
        modBus.addListener(::onConfigEvent)

        // Register during NeoForge's register event (registries are unfrozen at that point)
        modBus.addListener(::onRegister)

        // Register payloads on the mod event bus
        modBus.addListener(::registerPayloads)

        // Expose Item-handler capability for our Container BEs. Without this,
        // hoppers and the Export Chest's push side can't see them as inventories.
        modBus.addListener(::onRegisterCapabilities)

        modBus.addListener(damien.nodeworks.registry.NodeworksDataMaps::register)

        // Register game events on the NeoForge event bus
        NeoForge.EVENT_BUS.addListener(::onServerTick)
        NeoForge.EVENT_BUS.addListener(::onServerStarting)
        NeoForge.EVENT_BUS.addListener(::onServerStopping)
        NeoForge.EVENT_BUS.addListener(::onPlayerDisconnect)
        NeoForge.EVENT_BUS.addListener(::onRightClickBlock)
        NeoForge.EVENT_BUS.addListener(::onRegisterCommands)
        NeoForge.EVENT_BUS.addListener(::onDatapackSync)
        NeoForge.EVENT_BUS.addListener(::onBlockBreak)
        // A tag rule in `network:recipes` may match other sets once tags change.
        NeoForge.EVENT_BUS.addListener { _: net.neoforged.neoforge.event.TagsUpdatedEvent ->
            damien.nodeworks.script.RecipeHandlerRule.onTagsReloaded()
            // Tags decide which items an ingredient accepts, so remembered recipe matches may change.
            damien.nodeworks.script.CraftingRecipeCache.clear()
        }

        // Register client setup (bypasses KFF's AutoKotlinEventBusSubscriber). Gated
        // on `Dist.CLIENT` because [NeoForgeClientSetup.register] eagerly calls
        // [NodeworksGuide.register], which loads `guideme.Guide` types. GuideME is
        // declared `side = "CLIENT"` in neoforge.mods.toml so it's absent on a
        // dedicated server, calling this unconditionally would NoClassDefFoundError
        // during mod construction. JVM class loading is lazy enough that the
        // reference to NeoForgeClientSetup itself doesn't trigger loading until the
        // call resolves at runtime, so the gate is sufficient.
        if (FMLEnvironment.getDist() == Dist.CLIENT) {
            damien.nodeworks.client.NeoForgeClientSetup.register(modBus)
        }

        logger.info("Nodeworks initialized")
    }

    private fun onRegister(event: RegisterEvent) {
        // NeoForge fires RegisterEvent once per registry type.
        // Common code uses Registry.register() directly, which works during the event window.
        // ModBlocks registers both blocks AND block items, and ModItems registers standalone items.
        // ModBlockEntities depends on ModBlocks being loaded first.
        // We trigger all common registration on the BLOCK event (first one that fires)
        // since NeoForge's RegisterEvent actually allows cross-registry registration.
        event.register(Registries.BLOCK) {
            ModBlocks.initialize()
            // ModDataComponents MUST come before ModItems, items may reference
            // component types as defaults, and referencing an unregistered component
            // crashes the item constructor with an Unregistered value.
            damien.nodeworks.registry.ModDataComponents.initialize()
            ModItems.initialize()
            ModBlockEntities.initialize()
            damien.nodeworks.registry.ModEntityTypes.initialize()
            damien.nodeworks.registry.ModSoundEvents.initialize()
            // Recipe types + serializers + display types. Ordering:
            //   1. ModRecipeTypes, the RecipeType marker the recipe class references.
            //   2. ModRecipeDisplayTypes, the display Type referenced by Recipe.display()
            //      implementations. Must be registered before the serializer (below)
            //      because constructing a Recipe eagerly may touch display Type.
            //   3. ModRecipeSerializers, the MapCodec/StreamCodec pair that loads
            //      our JSON and syncs over the network.
            damien.nodeworks.registry.ModRecipeTypes.initialize()
            damien.nodeworks.registry.ModRecipeDisplayTypes.initialize()
            damien.nodeworks.registry.ModRecipeSerializers.initialize()
            damien.nodeworks.registry.ModCreativeTab.initialize()
        }

        // Worldgen features. Registered on the FEATURE event so the configured-
        // feature JSON can resolve its `type` reference. Single-feature registry
        // for now, swap to a dedicated init object if more land here.
        event.register(Registries.FEATURE) {
            Registry.register(
                BuiltInRegistries.FEATURE,
                ResourceKey.create(
                    Registries.FEATURE,
                    Identifier.fromNamespaceAndPath("nodeworks", "celestine_ore"),
                ),
                damien.nodeworks.worldgen.CelestineOreFeature(
                    net.minecraft.world.level.levelgen.feature.configurations.NoneFeatureConfiguration.CODEC
                ),
            )
        }

        // Register menu types
        event.register(Registries.MENU) {
            ModScreenHandlers.TERMINAL = Registry.register(
                BuiltInRegistries.MENU,
                ResourceKey.create(Registries.MENU, Identifier.fromNamespaceAndPath("nodeworks", "terminal")),
                IMenuTypeExtension.create { syncId, inv, buf ->
                    val data = TerminalOpenData.STREAM_CODEC.decode(buf)
                    TerminalScreenHandler.clientFactory(syncId, inv, data)
                }
            )
            ModScreenHandlers.INSTRUCTION_SET = Registry.register(
                BuiltInRegistries.MENU,
                ResourceKey.create(Registries.MENU, Identifier.fromNamespaceAndPath("nodeworks", "instruction_set")),
                IMenuTypeExtension.create { syncId, inv, buf ->
                    val data = InstructionSetOpenData.STREAM_CODEC.decode(buf)
                    InstructionSetScreenHandler.clientFactory(syncId, inv, data)
                }
            )
            ModScreenHandlers.INSTRUCTION_STORAGE = Registry.register(
                BuiltInRegistries.MENU,
                ResourceKey.create(Registries.MENU, Identifier.fromNamespaceAndPath("nodeworks", "instruction_storage")),
                IMenuTypeExtension.create { syncId, inv, buf ->
                    val data = InstructionStorageOpenData.STREAM_CODEC.decode(buf)
                    InstructionStorageScreenHandler.clientFactory(syncId, inv, data)
                }
            )
            ModScreenHandlers.NODE_SIDE = Registry.register(
                BuiltInRegistries.MENU,
                ResourceKey.create(Registries.MENU, Identifier.fromNamespaceAndPath("nodeworks", "node_side")),
                IMenuTypeExtension.create { syncId, inv, buf ->
                    val data = NodeSideOpenData.STREAM_CODEC.decode(buf)
                    NodeSideScreenHandler.clientFactory(syncId, inv, data)
                }
            )
            ModScreenHandlers.INVENTORY_TERMINAL = Registry.register(
                BuiltInRegistries.MENU,
                ResourceKey.create(Registries.MENU, Identifier.fromNamespaceAndPath("nodeworks", "inventory_terminal")),
                IMenuTypeExtension.create { syncId, inv, buf ->
                    val data = InventoryTerminalOpenData.STREAM_CODEC.decode(buf)
                    InventoryTerminalMenu.clientFactory(syncId, inv, data)
                }
            )
            ModScreenHandlers.NETWORK_CONTROLLER = Registry.register(
                BuiltInRegistries.MENU,
                ResourceKey.create(Registries.MENU, Identifier.fromNamespaceAndPath("nodeworks", "network_controller")),
                IMenuTypeExtension.create { syncId, inv, buf ->
                    val data = NetworkControllerOpenData.STREAM_CODEC.decode(buf)
                    NetworkControllerMenu.clientFactory(syncId, inv, data)
                }
            )
            ModScreenHandlers.VARIABLE = Registry.register(
                BuiltInRegistries.MENU,
                ResourceKey.create(Registries.MENU, Identifier.fromNamespaceAndPath("nodeworks", "variable")),
                IMenuTypeExtension.create { syncId, inv, buf ->
                    val data = VariableOpenData.STREAM_CODEC.decode(buf)
                    VariableMenu.clientFactory(syncId, inv, data)
                }
            )
            ModScreenHandlers.CRAFTING_CORE = Registry.register(
                BuiltInRegistries.MENU,
                ResourceKey.create(Registries.MENU, Identifier.fromNamespaceAndPath("nodeworks", "crafting_core")),
                IMenuTypeExtension.create { syncId, inv, buf ->
                    val data = CraftingCoreOpenData.STREAM_CODEC.decode(buf)
                    CraftingCoreMenu.clientFactory(syncId, inv, data)
                }
            )
            ModScreenHandlers.PROCESSING_SET = Registry.register(
                BuiltInRegistries.MENU,
                ResourceKey.create(Registries.MENU, Identifier.fromNamespaceAndPath("nodeworks", "processing_set")),
                IMenuTypeExtension.create { syncId, inv, buf ->
                    val data = ProcessingSetOpenData.STREAM_CODEC.decode(buf)
                    ProcessingSetScreenHandler.clientFactory(syncId, inv, data)
                }
            )
            ModScreenHandlers.PROCESSING_STORAGE = Registry.register(
                BuiltInRegistries.MENU,
                ResourceKey.create(Registries.MENU, Identifier.fromNamespaceAndPath("nodeworks", "processing_storage")),
                IMenuTypeExtension.create { syncId, inv, buf ->
                    val data = ProcessingStorageOpenData.STREAM_CODEC.decode(buf)
                    ProcessingStorageScreenHandler.clientFactory(syncId, inv, data)
                }
            )
            ModScreenHandlers.BROADCAST_ANTENNA = Registry.register(
                BuiltInRegistries.MENU,
                ResourceKey.create(Registries.MENU, Identifier.fromNamespaceAndPath("nodeworks", "broadcast_antenna")),
                IMenuTypeExtension.create { syncId, inv, buf ->
                    val data = damien.nodeworks.screen.BroadcastAntennaOpenData.STREAM_CODEC.decode(buf)
                    damien.nodeworks.screen.BroadcastAntennaMenu.clientFactory(syncId, inv, data)
                }
            )
            ModScreenHandlers.RECEIVER_ANTENNA = Registry.register(
                BuiltInRegistries.MENU,
                ResourceKey.create(Registries.MENU, Identifier.fromNamespaceAndPath("nodeworks", "receiver_antenna")),
                IMenuTypeExtension.create { syncId, inv, buf ->
                    val data = damien.nodeworks.screen.ReceiverAntennaOpenData.STREAM_CODEC.decode(buf)
                    damien.nodeworks.screen.ReceiverAntennaMenu.clientFactory(syncId, inv, data)
                }
            )
            ModScreenHandlers.DIAGNOSTIC = Registry.register(
                BuiltInRegistries.MENU,
                ResourceKey.create(Registries.MENU, Identifier.fromNamespaceAndPath("nodeworks", "diagnostic")),
                IMenuTypeExtension.create { syncId, inv, buf ->
                    val data = damien.nodeworks.screen.DiagnosticOpenData.STREAM_CODEC.decode(buf)
                    damien.nodeworks.screen.DiagnosticMenu.clientFactory(syncId, inv, data)
                }
            )
            ModScreenHandlers.CARD_PROGRAMMER = Registry.register(
                BuiltInRegistries.MENU,
                ResourceKey.create(Registries.MENU, Identifier.fromNamespaceAndPath("nodeworks", "card_programmer")),
                IMenuTypeExtension.create { syncId, inv, buf ->
                    val data = damien.nodeworks.screen.CardProgrammerOpenData.STREAM_CODEC.decode(buf)
                    damien.nodeworks.screen.CardProgrammerMenu.clientFactory(syncId, inv, data)
                }
            )
            ModScreenHandlers.STORAGE_CARD = Registry.register(
                BuiltInRegistries.MENU,
                ResourceKey.create(Registries.MENU, Identifier.fromNamespaceAndPath("nodeworks", "storage_card")),
                IMenuTypeExtension.create { syncId, inv, buf ->
                    val data = damien.nodeworks.screen.StorageCardOpenData.STREAM_CODEC.decode(buf)
                    damien.nodeworks.screen.StorageCardMenu.clientFactory(syncId, inv, data)
                }
            )
            ModScreenHandlers.TRANSFER_CARD = Registry.register(
                BuiltInRegistries.MENU,
                ResourceKey.create(Registries.MENU, Identifier.fromNamespaceAndPath("nodeworks", "transfer_card")),
                IMenuTypeExtension.create { syncId, inv, buf ->
                    val data = damien.nodeworks.screen.TransferCardOpenData.STREAM_CODEC.decode(buf)
                    damien.nodeworks.screen.TransferCardMenu.clientFactory(syncId, inv, data)
                }
            )
            ModScreenHandlers.CARD_SETTINGS = Registry.register(
                BuiltInRegistries.MENU,
                ResourceKey.create(Registries.MENU, Identifier.fromNamespaceAndPath("nodeworks", "card_settings")),
                IMenuTypeExtension.create { syncId, inv, buf ->
                    val data = damien.nodeworks.screen.CardSettingsOpenData.STREAM_CODEC.decode(buf)
                    damien.nodeworks.screen.CardSettingsMenu.clientFactory(syncId, inv, data)
                }
            )
            ModScreenHandlers.BREAKER = Registry.register(
                BuiltInRegistries.MENU,
                ResourceKey.create(Registries.MENU, Identifier.fromNamespaceAndPath("nodeworks", "breaker")),
                IMenuTypeExtension.create { syncId, inv, buf ->
                    val data = damien.nodeworks.screen.BreakerOpenData.STREAM_CODEC.decode(buf)
                    damien.nodeworks.screen.BreakerMenu.clientFactory(syncId, inv, data)
                }
            )
            ModScreenHandlers.PLACER = Registry.register(
                BuiltInRegistries.MENU,
                ResourceKey.create(Registries.MENU, Identifier.fromNamespaceAndPath("nodeworks", "placer")),
                IMenuTypeExtension.create { syncId, inv, buf ->
                    val data = damien.nodeworks.screen.PlacerOpenData.STREAM_CODEC.decode(buf)
                    damien.nodeworks.screen.PlacerMenu.clientFactory(syncId, inv, data)
                }
            )
            ModScreenHandlers.IMPORT_CHEST = Registry.register(
                BuiltInRegistries.MENU,
                ResourceKey.create(Registries.MENU, Identifier.fromNamespaceAndPath("nodeworks", "import_chest")),
                IMenuTypeExtension.create { syncId, inv, buf ->
                    val data = damien.nodeworks.screen.ImportChestOpenData.STREAM_CODEC.decode(buf)
                    damien.nodeworks.screen.ImportChestMenu.clientFactory(syncId, inv, data)
                }
            )
            ModScreenHandlers.EXPORT_CHEST = Registry.register(
                BuiltInRegistries.MENU,
                ResourceKey.create(Registries.MENU, Identifier.fromNamespaceAndPath("nodeworks", "export_chest")),
                IMenuTypeExtension.create { syncId, inv, buf ->
                    val data = damien.nodeworks.screen.ExportChestOpenData.STREAM_CODEC.decode(buf)
                    damien.nodeworks.screen.ExportChestMenu.clientFactory(syncId, inv, data)
                }
            )
            ModScreenHandlers.USER = Registry.register(
                BuiltInRegistries.MENU,
                ResourceKey.create(Registries.MENU, Identifier.fromNamespaceAndPath("nodeworks", "user")),
                IMenuTypeExtension.create { syncId, inv, buf ->
                    val data = damien.nodeworks.screen.UserOpenData.STREAM_CODEC.decode(buf)
                    damien.nodeworks.screen.UserMenu.clientFactory(syncId, inv, data)
                }
            )
            ModScreenHandlers.PROCESSING_HANDLER = Registry.register(
                BuiltInRegistries.MENU,
                ResourceKey.create(Registries.MENU, Identifier.fromNamespaceAndPath("nodeworks", "processing_handler")),
                IMenuTypeExtension.create { syncId, inv, buf ->
                    val data = damien.nodeworks.screen.ProcessingHandlerOpenData.STREAM_CODEC.decode(buf)
                    damien.nodeworks.screen.ProcessingHandlerMenu.clientFactory(syncId, inv, data)
                }
            )
            ModScreenHandlers.MULTI_PROCESSING_HANDLER = Registry.register(
                BuiltInRegistries.MENU,
                ResourceKey.create(Registries.MENU, Identifier.fromNamespaceAndPath("nodeworks", "multi_processing_handler")),
                IMenuTypeExtension.create { syncId, inv, buf ->
                    val data = damien.nodeworks.screen.MultiProcessingHandlerOpenData.STREAM_CODEC.decode(buf)
                    damien.nodeworks.screen.MultiProcessingHandlerMenu.clientFactory(syncId, inv, data)
                }
            )
            ModScreenHandlers.STORAGE_METER = Registry.register(
                BuiltInRegistries.MENU,
                ResourceKey.create(Registries.MENU, Identifier.fromNamespaceAndPath("nodeworks", "storage_meter")),
                IMenuTypeExtension.create { syncId, inv, buf ->
                    val data = damien.nodeworks.screen.StorageMeterOpenData.STREAM_CODEC.decode(buf)
                    damien.nodeworks.screen.StorageMeterMenu.clientFactory(syncId, inv, data)
                }
            )
            ModScreenHandlers.CRAFT_REQUESTER = Registry.register(
                BuiltInRegistries.MENU,
                ResourceKey.create(Registries.MENU, Identifier.fromNamespaceAndPath("nodeworks", "craft_requester")),
                IMenuTypeExtension.create { syncId, inv, buf ->
                    val data = damien.nodeworks.screen.CraftRequesterOpenData.STREAM_CODEC.decode(buf)
                    damien.nodeworks.screen.CraftRequesterMenu.clientFactory(syncId, inv, data)
                }
            )
            ModScreenHandlers.initialize()
        }
    }

    /** Register the new ResourceHandler-based item capability for our chest BEs.
     *  Vanilla chest BEs are registered automatically by NeoForge, mod BEs that
     *  implement [net.minecraft.world.Container] need explicit wiring or external
     *  inserters (hoppers, the Export Chest's `pushToAdjacent`) silently see the
     *  block as a no-op. */
    private fun onRegisterCapabilities(event: net.neoforged.neoforge.capabilities.RegisterCapabilitiesEvent) {
        val itemBlock = net.neoforged.neoforge.capabilities.Capabilities.Item.BLOCK
        event.registerBlockEntity(itemBlock, ModBlockEntities.IMPORT_CHEST) { be, _ ->
            net.neoforged.neoforge.transfer.item.VanillaContainerWrapper.of(be)
        }
        event.registerBlockEntity(itemBlock, ModBlockEntities.EXPORT_CHEST) { be, _ ->
            net.neoforged.neoforge.transfer.item.VanillaContainerWrapper.of(be)
        }
    }

    private fun registerPayloads(event: RegisterPayloadHandlersEvent) {
        val registrar = event.registrar("nodeworks")

        // C2S payloads
        registrar.playToServer(RunScriptPayload.TYPE, RunScriptPayload.CODEC, NeoForgeTerminalPackets::handleRunScript)
        registrar.playToServer(StopScriptPayload.TYPE, StopScriptPayload.CODEC, NeoForgeTerminalPackets::handleStopScript)
        registrar.playToServer(SaveScriptPayload.TYPE, SaveScriptPayload.CODEC, NeoForgeTerminalPackets::handleSaveScript)
        registrar.playToServer(CreateScriptTabPayload.TYPE, CreateScriptTabPayload.CODEC, NeoForgeTerminalPackets::handleCreateScriptTab)
        registrar.playToServer(DeleteScriptTabPayload.TYPE, DeleteScriptTabPayload.CODEC, NeoForgeTerminalPackets::handleDeleteScriptTab)
        registrar.playToServer(ToggleAutoRunPayload.TYPE, ToggleAutoRunPayload.CODEC, NeoForgeTerminalPackets::handleToggleAutoRun)
        registrar.playToServer(SetLayoutPayload.TYPE, SetLayoutPayload.CODEC, NeoForgeTerminalPackets::handleSetLayout)
        registrar.playToServer(SwitchNodeSidePayload.TYPE, SwitchNodeSidePayload.CODEC) { payload, context ->
            context.enqueueWork {
                val player = context.player()
                val menu = player.containerMenu
                if (menu is NodeSideScreenHandler) {
                    val side = net.minecraft.core.Direction.entries.getOrNull(payload.sideOrdinal) ?: return@enqueueWork
                    menu.switchSide(side)
                }
            }
        }
        // SetStoragePriorityPayload removed, priority is now per-card via StorageCard GUI
        registrar.playToServer(OpenInstructionSetPayload.TYPE, OpenInstructionSetPayload.CODEC, NeoForgeTerminalPackets::handleOpenInstructionSet)
        registrar.playToServer(SetInstructionGridPayload.TYPE, SetInstructionGridPayload.CODEC, NeoForgeTerminalPackets::handleSetInstructionGrid)
        registrar.playToServer(InvTerminalClickPayload.TYPE, InvTerminalClickPayload.CODEC) { payload, context ->
            context.enqueueWork {
                val player = context.player()
                val menu = player.containerMenu
                if (menu is damien.nodeworks.screen.InventoryTerminalMenu && menu.containerId == payload.containerId) {
                    if (payload.kind == 1.toByte()) {
                        menu.handleFluidGridClick(player, payload.itemId, payload.action)
                    } else {
                        menu.handleGridClick(player, payload.itemId, payload.action, payload.componentsPatch)
                    }
                }
            }
        }
        registrar.playToServer(
            damien.nodeworks.network.OpenPortableTerminalPayload.TYPE,
            damien.nodeworks.network.OpenPortableTerminalPayload.CODEC,
        ) { _, context ->
            context.enqueueWork {
                val player = context.player() as? net.minecraft.server.level.ServerPlayer ?: return@enqueueWork
                damien.nodeworks.item.PortableTerminalOpener.openFromInventory(player)
            }
        }
        registrar.playToServer(InvTerminalSlotClickPayload.TYPE, InvTerminalSlotClickPayload.CODEC) { payload, context ->
            context.enqueueWork {
                val player = context.player()
                val menu = player.containerMenu
                if (menu is damien.nodeworks.screen.InventoryTerminalMenu && menu.containerId == payload.containerId) {
                    menu.handlePlayerSlotClick(player, payload.slotIndex, payload.action)
                }
            }
        }
        registrar.playToServer(InvTerminalCraftPayload.TYPE, InvTerminalCraftPayload.CODEC) { payload, context ->
            context.enqueueWork {
                val player = context.player()
                val menu = player.containerMenu
                if (menu is damien.nodeworks.screen.InventoryTerminalMenu && menu.containerId == payload.containerId) {
                    menu.handleCraftRequest(player, payload.itemId, payload.count, payload.componentsPatch)
                }
            }
        }
        registrar.playToServer(CraftQueueExtractPayload.TYPE, CraftQueueExtractPayload.CODEC) { payload, context ->
            context.enqueueWork {
                val player = context.player()
                val menu = player.containerMenu
                if (menu is damien.nodeworks.screen.InventoryTerminalMenu && menu.containerId == payload.containerId) {
                    menu.handleQueueExtract(player, payload.entryId, payload.action)
                }
            }
        }
        registrar.playToServer(InvTerminalCraftGridActionPayload.TYPE, InvTerminalCraftGridActionPayload.CODEC) { payload, context ->
            context.enqueueWork {
                val player = context.player()
                val menu = player.containerMenu
                if (menu is damien.nodeworks.screen.InventoryTerminalMenu && menu.containerId == payload.containerId) {
                    menu.handleCraftGridAction(player, payload.action)
                }
            }
        }
        registrar.playToServer(InvTerminalChannelPrefsPayload.TYPE, InvTerminalChannelPrefsPayload.CODEC) { payload, context ->
            context.enqueueWork {
                damien.nodeworks.screen.InvTerminalChannelPrefs.replace(context.player().uuid, payload.entries, damien.nodeworks.platform.PlatformServices.modState.tickCount)
            }
        }
        registrar.playToServer(InvTerminalSetChannelPayload.TYPE, InvTerminalSetChannelPayload.CODEC) { payload, context ->
            context.enqueueWork {
                val menu = context.player().containerMenu
                if (menu is damien.nodeworks.screen.InventoryTerminalMenu && menu.containerId == payload.containerId) {
                    menu.selectChannel(damien.nodeworks.network.ChannelFilter.fromNbtInt(payload.channel))
                }
            }
        }
        registrar.playToServer(InvTerminalCollectPayload.TYPE, InvTerminalCollectPayload.CODEC) { payload, context ->
            context.enqueueWork {
                val player = context.player()
                val menu = player.containerMenu
                if (menu is damien.nodeworks.screen.InventoryTerminalMenu && menu.containerId == payload.containerId) {
                    menu.handleCollect(player, payload.itemId)
                }
            }
        }
        registrar.playToServer(InvTerminalDistributePayload.TYPE, InvTerminalDistributePayload.CODEC) { payload, context ->
            context.enqueueWork {
                val player = context.player()
                val menu = player.containerMenu
                if (menu is damien.nodeworks.screen.InventoryTerminalMenu && menu.containerId == payload.containerId) {
                    menu.handleDistribute(player, payload.slotType, payload.slotIndices)
                }
            }
        }
        registrar.playToServer(InvTerminalCraftGridPayload.TYPE, InvTerminalCraftGridPayload.CODEC) { payload, context ->
            context.enqueueWork {
                val player = context.player()
                val menu = player.containerMenu
                if (menu is damien.nodeworks.screen.InventoryTerminalMenu && menu.containerId == payload.containerId) {
                    menu.handleCraftGridFill(player, payload.recipeId, payload.fallback)
                }
            }
        }

        registrar.playToServer(ControllerSettingsPayload.TYPE, ControllerSettingsPayload.CODEC) { payload, context ->
            context.enqueueWork {
                val player = context.player()
                val level = player.level() as? ServerLevel ?: return@enqueueWork
                val entity = level.getBlockEntity(payload.pos) as? damien.nodeworks.block.entity.NetworkControllerBlockEntity ?: return@enqueueWork
                if (!player.blockPosition().closerThan(payload.pos, 8.0)) return@enqueueWork
                when (payload.key) {
                    "color" -> entity.networkColor = payload.intValue
                    "redstone" -> entity.redstoneMode = payload.intValue
                    "glow" -> entity.nodeGlowStyle = payload.intValue
                    "name" -> entity.networkName = payload.strValue
                    "retry" -> entity.handlerRetryLimit = payload.intValue
                    "chunkload" -> entity.setChunkLoadingEnabled(payload.intValue != 0)
                    "laserenable" -> entity.laserEnabled = payload.intValue != 0
                    "lasermode" -> entity.laserMode = payload.intValue
                }
            }
        }

        registrar.playToServer(VariableSettingsPayload.TYPE, VariableSettingsPayload.CODEC) { payload, context ->
            context.enqueueWork {
                val player = context.player()
                val level = player.level() as? ServerLevel ?: return@enqueueWork
                val entity = level.getBlockEntity(payload.pos) as? damien.nodeworks.block.entity.VariableBlockEntity ?: return@enqueueWork
                if (!player.blockPosition().closerThan(payload.pos, 8.0)) return@enqueueWork
                when (payload.key) {
                    "name" -> entity.variableName = payload.strValue
                    "type" -> entity.setType(damien.nodeworks.block.entity.VariableType.fromOrdinal(payload.intValue))
                    "value" -> entity.setValue(payload.strValue)
                    "toggle" -> entity.toggleValue()
                    "channel" -> entity.channel = runCatching {
                        net.minecraft.world.item.DyeColor.byId(payload.intValue)
                    }.getOrDefault(net.minecraft.world.item.DyeColor.WHITE)
                }
            }
        }

        // DeviceSettingsPayload, shared (Breaker, Placer, future devices). Dispatch
        // by reading the BlockEntity at [pos] and matching its concrete type. Same
        // proximity check as VariableSettingsPayload so a remote client can't tweak
        // settings on a device they're not standing near.
        registrar.playToServer(damien.nodeworks.network.DeviceSettingsPayload.TYPE, damien.nodeworks.network.DeviceSettingsPayload.CODEC) { payload, context ->
            context.enqueueWork {
                val player = context.player()
                val level = player.level() as? ServerLevel ?: return@enqueueWork
                if (!player.blockPosition().closerThan(payload.pos, 8.0)) return@enqueueWork
                // Per-player throttle, 2 ticks (~10 pkt/sec). Caps macro spam.
                // Null-check the map entry rather than using Long.MIN_VALUE as
                // a sentinel, since `now - Long.MIN_VALUE` overflows and would
                // drop the player's very first packet.
                val now = level.server.tickCount.toLong()
                val last = deviceSettingsLastTick[player.uuid]
                if (last != null && now - last < 2) return@enqueueWork
                deviceSettingsLastTick[player.uuid] = now
                val entity = level.getBlockEntity(payload.pos) ?: return@enqueueWork
                val newColor: net.minecraft.world.item.DyeColor? = if (payload.key == "channel") {
                    runCatching { net.minecraft.world.item.DyeColor.byId(payload.intValue) }.getOrNull()
                } else null
                when (entity) {
                    is damien.nodeworks.block.entity.BreakerBlockEntity -> {
                        when (payload.key) {
                            "name" -> entity.deviceName = payload.strValue
                            "channel" -> if (newColor != null) entity.channel = newColor
                            "filter" -> entity.filterRule = payload.strValue
                                .take(damien.nodeworks.screen.BreakerOpenData.MAX_FILTER_LENGTH)
                            "redstone" -> entity.redstoneMode = payload.intValue.coerceIn(0, 2)
                            "preview" -> entity.previewArea = payload.intValue != 0
                        }
                    }
                    is damien.nodeworks.block.entity.PlacerBlockEntity -> {
                        when (payload.key) {
                            "name" -> entity.deviceName = payload.strValue
                            "channel" -> if (newColor != null) entity.channel = newColor
                            "filter" -> entity.filterRule = payload.strValue
                                .take(damien.nodeworks.screen.PlacerOpenData.MAX_FILTER_LENGTH)
                            "redstone" -> entity.redstoneMode = payload.intValue.coerceIn(0, 2)
                            "preview" -> entity.previewArea = payload.intValue != 0
                        }
                    }
                    is damien.nodeworks.block.entity.ImportChestBlockEntity -> {
                        when (payload.key) {
                            "channel" -> entity.channel = damien.nodeworks.network.ChannelFilter.fromNbtInt(payload.intValue)
                            "redstone" -> entity.redstoneMode = payload.intValue.coerceIn(0, 2)
                            "roundRobin" -> entity.roundRobin = payload.intValue != 0
                            "tickInterval" -> entity.tickInterval = payload.intValue.coerceIn(
                                damien.nodeworks.block.entity.ImportChestBlockEntity.MIN_TICK_INTERVAL,
                                damien.nodeworks.block.entity.ImportChestBlockEntity.MAX_TICK_INTERVAL,
                            )
                        }
                    }
                    is damien.nodeworks.block.entity.ExportChestBlockEntity -> {
                        when (payload.key) {
                            "channel" -> entity.channel = damien.nodeworks.network.ChannelFilter.fromNbtInt(payload.intValue)
                            "pushFace" -> entity.pushFace = if (payload.intValue < 0) null
                                else net.minecraft.core.Direction.entries.getOrNull(payload.intValue)
                            "redstone" -> entity.redstoneMode = payload.intValue.coerceIn(0, 2)
                            "tickInterval" -> entity.tickInterval = payload.intValue.coerceIn(
                                damien.nodeworks.block.entity.ExportChestBlockEntity.MIN_TICK_INTERVAL,
                                damien.nodeworks.block.entity.ExportChestBlockEntity.MAX_TICK_INTERVAL,
                            )
                        }
                    }
                    is damien.nodeworks.block.entity.UserBlockEntity -> {
                        when (payload.key) {
                            "name" -> entity.deviceName = payload.strValue
                            "channel" -> if (newColor != null) entity.channel = newColor
                            "filter" -> entity.filterRule = payload.strValue
                                .take(damien.nodeworks.screen.UserOpenData.MAX_FILTER_LENGTH)
                            "redstone" -> entity.redstoneMode = payload.intValue.coerceIn(0, 2)
                            "mode" -> {
                                // Coerce explicitly so an out-of-range payload
                                // doesn't silently route to INSTANT, matches
                                // the `redstone` pattern above.
                                val ord = payload.intValue.coerceIn(
                                    0,
                                    damien.nodeworks.block.entity.UserBlockEntity.UseMode.entries.size - 1,
                                )
                                entity.mode =
                                    damien.nodeworks.block.entity.UserBlockEntity.UseMode.entries[ord]
                            }
                            "preview" -> entity.previewArea = payload.intValue != 0
                        }
                    }
                    is damien.nodeworks.block.entity.StorageMeterBlockEntity -> {
                        when (payload.key) {
                            "channel" -> entity.channel = damien.nodeworks.network.ChannelFilter.fromNbtInt(payload.intValue)
                            // Caps match the GUI clamp, MAX_INT from a crafted
                            // client would have the meter chase a 2B threshold.
                            "threshold" -> entity.threshold = payload.intValue.coerceIn(0, 1_000_000)
                            "autocraft" -> entity.autocraftEnabled = payload.intValue != 0
                        }
                    }
                    is damien.nodeworks.block.entity.CraftRequesterBlockEntity -> {
                        when (payload.key) {
                            "channel" -> entity.outputChannel = damien.nodeworks.network.ChannelFilter.fromNbtInt(payload.intValue)
                            // Caps match the GUI clamp, see Meter above.
                            "batch" -> entity.batchSize = payload.intValue.coerceIn(1, 1_000_000)
                        }
                    }
                }
            }
        }

        registrar.playToServer(SetProcessingApiDataPayload.TYPE, SetProcessingApiDataPayload.CODEC) { payload, context ->
            context.enqueueWork {
                val player = context.player()
                val menu = player.containerMenu
                if (menu is damien.nodeworks.screen.ProcessingSetScreenHandler && menu.containerId == payload.containerId) {
                    when (payload.key) {
                        "input" -> menu.setInputCount(payload.slotIndex, payload.value)
                        "output" -> menu.setOutputCount(payload.slotIndex, payload.value)
                        "timeout" -> menu.setTimeout(payload.value)
                        "serial" -> {
                            menu.serial = payload.value != 0
                            menu.markDirty()
                        }
                        "fuzzy" -> {
                            menu.fuzzy = payload.value != 0
                            menu.markDirty()
                        }
                        "metadataAny" -> {
                            menu.metadataAny = payload.value != 0
                            menu.markDirty()
                        }
                        "optional" -> menu.setOutputOptional(payload.slotIndex, payload.value != 0)
                        "clear" -> menu.clearAll()
                    }
                }
            }
        }

        registrar.playToServer(SetProcessingApiNamePayload.TYPE, SetProcessingApiNamePayload.CODEC) { payload, context ->
            context.enqueueWork {
                val player = context.player()
                val menu = player.containerMenu
                if (menu is damien.nodeworks.screen.ProcessingSetScreenHandler && menu.containerId == payload.containerId) {
                    menu.cardName = payload.name.take(32)
                    menu.markDirty()
                }
            }
        }

        registrar.playToServer(SetProcessingSetRecipeTagPayload.TYPE, SetProcessingSetRecipeTagPayload.CODEC) { payload, context ->
            context.enqueueWork {
                val player = context.player()
                val menu = player.containerMenu
                if (menu is damien.nodeworks.screen.ProcessingSetScreenHandler && menu.containerId == payload.containerId) {
                    menu.recipeTag = damien.nodeworks.card.RecipeTags.normalize(payload.recipeTag)
                    menu.markDirty()
                }
            }
        }

        registrar.playToServer(SetStorageCardFilterRulesPayload.TYPE, SetStorageCardFilterRulesPayload.CODEC) { payload, context ->
            context.enqueueWork {
                val player = context.player()
                val menu = player.containerMenu
                if (menu is damien.nodeworks.screen.FilterRuleMenu && menu.containerId == payload.containerId) {
                    menu.replaceFilterRules(payload.rules)
                }
            }
        }

        registrar.playToServer(
            damien.nodeworks.network.SetExportChestFilterRulesPayload.TYPE,
            damien.nodeworks.network.SetExportChestFilterRulesPayload.CODEC,
        ) { payload, context ->
            context.enqueueWork {
                val player = context.player()
                val menu = player.containerMenu as? damien.nodeworks.screen.ExportChestMenu ?: return@enqueueWork
                if (menu.containerId != payload.containerId) return@enqueueWork
                // 8 m proximity gate, matches DeviceSettingsPayload's check on
                // the same chest's other settings. Without it, players up to
                // the menu's 64 m stillValid range could spam filter-rule
                // changes from beyond the design's settings range.
                if (!player.blockPosition().closerThan(menu.devicePos, 8.0)) return@enqueueWork
                val level = player.level() as? ServerLevel ?: return@enqueueWork
                val entity = level.getBlockEntity(menu.devicePos) as? damien.nodeworks.block.entity.ExportChestBlockEntity ?: return@enqueueWork
                entity.filterRules = payload.rules
                menu.applyFilterRulesFromServer(payload.rules)
            }
        }

        // Processing Handler GUI -> server messages. All four share the same
        // 8 m proximity gate as the other device settings payloads.
        registrar.playToServer(
            damien.nodeworks.network.ProcessingHandlerBindPayload.TYPE,
            damien.nodeworks.network.ProcessingHandlerBindPayload.CODEC,
        ) { payload, context ->
            context.enqueueWork {
                val player = context.player() as? net.minecraft.server.level.ServerPlayer ?: return@enqueueWork
                val level = player.level() as ServerLevel
                if (!player.blockPosition().closerThan(payload.pos, 8.0)) return@enqueueWork
                val entity = level.getBlockEntity(payload.pos) as? damien.nodeworks.block.entity.ProcessingHandlerBlockEntity ?: return@enqueueWork
                damien.nodeworks.screen.ProcessingHandlerServerLogic.bind(level, entity, payload.processingApiName)
                damien.nodeworks.screen.ProcessingHandlerServerLogic.pushStateSyncIfOpen(level, player, entity)
            }
        }
        registrar.playToServer(
            damien.nodeworks.network.ProcessingHandlerUnbindPayload.TYPE,
            damien.nodeworks.network.ProcessingHandlerUnbindPayload.CODEC,
        ) { payload, context ->
            context.enqueueWork {
                val player = context.player() as? net.minecraft.server.level.ServerPlayer ?: return@enqueueWork
                val level = player.level() as ServerLevel
                if (!player.blockPosition().closerThan(payload.pos, 8.0)) return@enqueueWork
                val entity = level.getBlockEntity(payload.pos) as? damien.nodeworks.block.entity.ProcessingHandlerBlockEntity ?: return@enqueueWork
                entity.unbind()
                damien.nodeworks.screen.ProcessingHandlerServerLogic.pushStateSyncIfOpen(level, player, entity)
            }
        }
        registrar.playToServer(
            damien.nodeworks.network.ProcessingHandlerSetInputChannelPayload.TYPE,
            damien.nodeworks.network.ProcessingHandlerSetInputChannelPayload.CODEC,
        ) { payload, context ->
            context.enqueueWork {
                val player = context.player()
                val level = player.level() as? ServerLevel ?: return@enqueueWork
                if (!player.blockPosition().closerThan(payload.pos, 8.0)) return@enqueueWork
                val entity = level.getBlockEntity(payload.pos) as? damien.nodeworks.block.entity.ProcessingHandlerBlockEntity ?: return@enqueueWork
                val color = runCatching { net.minecraft.world.item.DyeColor.byId(payload.channelId) }.getOrNull() ?: return@enqueueWork
                entity.setInputChannel(damien.nodeworks.script.BufferKey.Key(payload.itemId, payload.componentsHash), color)
            }
        }
        registrar.playToServer(
            damien.nodeworks.network.ProcessingHandlerSetAllInputsPayload.TYPE,
            damien.nodeworks.network.ProcessingHandlerSetAllInputsPayload.CODEC,
        ) { payload, context ->
            context.enqueueWork {
                val player = context.player()
                val level = player.level() as? ServerLevel ?: return@enqueueWork
                if (!player.blockPosition().closerThan(payload.pos, 8.0)) return@enqueueWork
                val entity = level.getBlockEntity(payload.pos) as? damien.nodeworks.block.entity.ProcessingHandlerBlockEntity ?: return@enqueueWork
                val color = runCatching { net.minecraft.world.item.DyeColor.byId(payload.channelId) }.getOrNull() ?: return@enqueueWork
                entity.setAllInputChannels(color)
            }
        }
        registrar.playToServer(
            damien.nodeworks.network.ProcessingHandlerSetOutputPayload.TYPE,
            damien.nodeworks.network.ProcessingHandlerSetOutputPayload.CODEC,
        ) { payload, context ->
            context.enqueueWork {
                val player = context.player()
                val level = player.level() as? ServerLevel ?: return@enqueueWork
                if (!player.blockPosition().closerThan(payload.pos, 8.0)) return@enqueueWork
                val entity = level.getBlockEntity(payload.pos) as? damien.nodeworks.block.entity.ProcessingHandlerBlockEntity ?: return@enqueueWork
                val color = runCatching { net.minecraft.world.item.DyeColor.byId(payload.channelId) }.getOrNull() ?: return@enqueueWork
                entity.setOutputChannel(color)
            }
        }

        // Multi-Processing Handler GUI -> server messages, same 8 m gate.
        registrar.playToServer(
            damien.nodeworks.network.MultiProcessingHandlerTogglePayload.TYPE,
            damien.nodeworks.network.MultiProcessingHandlerTogglePayload.CODEC,
        ) { payload, context ->
            context.enqueueWork {
                val player = context.player() as? net.minecraft.server.level.ServerPlayer ?: return@enqueueWork
                val level = player.level() as ServerLevel
                if (!player.blockPosition().closerThan(payload.pos, 8.0)) return@enqueueWork
                val entity = level.getBlockEntity(payload.pos) as? damien.nodeworks.block.entity.MultiProcessingHandlerBlockEntity ?: return@enqueueWork
                // The block entity sync carries the new bound list, the screen reads it live.
                damien.nodeworks.screen.MultiProcessingHandlerServerLogic.toggle(level, entity, payload.processingApiName, payload.selected)
            }
        }
        registrar.playToServer(
            damien.nodeworks.network.MultiProcessingHandlerSetChannelPayload.TYPE,
            damien.nodeworks.network.MultiProcessingHandlerSetChannelPayload.CODEC,
        ) { payload, context ->
            context.enqueueWork {
                val player = context.player()
                val level = player.level() as? ServerLevel ?: return@enqueueWork
                if (!player.blockPosition().closerThan(payload.pos, 8.0)) return@enqueueWork
                val entity = level.getBlockEntity(payload.pos) as? damien.nodeworks.block.entity.MultiProcessingHandlerBlockEntity ?: return@enqueueWork
                val color = runCatching { net.minecraft.world.item.DyeColor.byId(payload.channelId) }.getOrNull() ?: return@enqueueWork
                if (payload.output) entity.setOutputChannel(color) else entity.setInputChannel(color)
            }
        }
        registrar.playToServer(
            damien.nodeworks.network.MultiProcessingHandlerToggleTagPayload.TYPE,
            damien.nodeworks.network.MultiProcessingHandlerToggleTagPayload.CODEC,
        ) { payload, context ->
            context.enqueueWork {
                val player = context.player()
                val level = player.level() as? ServerLevel ?: return@enqueueWork
                if (!player.blockPosition().closerThan(payload.pos, 8.0)) return@enqueueWork
                val entity = level.getBlockEntity(payload.pos) as? damien.nodeworks.block.entity.MultiProcessingHandlerBlockEntity ?: return@enqueueWork
                damien.nodeworks.screen.MultiProcessingHandlerServerLogic.toggleTag(level, entity, payload.recipeTag, payload.selected)
            }
        }
        registrar.playToServer(
            damien.nodeworks.network.MultiProcessingHandlerSetModePayload.TYPE,
            damien.nodeworks.network.MultiProcessingHandlerSetModePayload.CODEC,
        ) { payload, context ->
            context.enqueueWork {
                val player = context.player()
                val level = player.level() as? ServerLevel ?: return@enqueueWork
                if (!player.blockPosition().closerThan(payload.pos, 8.0)) return@enqueueWork
                val entity = level.getBlockEntity(payload.pos) as? damien.nodeworks.block.entity.MultiProcessingHandlerBlockEntity ?: return@enqueueWork
                damien.nodeworks.screen.MultiProcessingHandlerServerLogic.setTagMode(level, entity, payload.tagMode)
            }
        }
        registrar.playToServer(
            damien.nodeworks.network.MultiProcessingHandlerSetParallelPayload.TYPE,
            damien.nodeworks.network.MultiProcessingHandlerSetParallelPayload.CODEC,
        ) { payload, context ->
            context.enqueueWork {
                val player = context.player()
                val level = player.level() as? ServerLevel ?: return@enqueueWork
                if (!player.blockPosition().closerThan(payload.pos, 8.0)) return@enqueueWork
                val entity = level.getBlockEntity(payload.pos) as? damien.nodeworks.block.entity.MultiProcessingHandlerBlockEntity ?: return@enqueueWork
                entity.setParallel(payload.enabled)
            }
        }
        registrar.playToServer(
            damien.nodeworks.network.MultiProcessingHandlerSetDistributedPayload.TYPE,
            damien.nodeworks.network.MultiProcessingHandlerSetDistributedPayload.CODEC,
        ) { payload, context ->
            context.enqueueWork {
                val player = context.player()
                val level = player.level() as? ServerLevel ?: return@enqueueWork
                if (!player.blockPosition().closerThan(payload.pos, 8.0)) return@enqueueWork
                val entity = level.getBlockEntity(payload.pos) as? damien.nodeworks.block.entity.MultiProcessingHandlerBlockEntity ?: return@enqueueWork
                entity.setDistributed(payload.enabled)
            }
        }

        registrar.playToServer(SetCardNamePayload.TYPE, SetCardNamePayload.CODEC) { payload, context ->
            context.enqueueWork {
                val player = context.player()
                when (val menu = player.containerMenu) {
                    is damien.nodeworks.screen.StorageCardMenu ->
                        if (menu.containerId == payload.containerId) menu.setCardName(player, payload.name)
                    is damien.nodeworks.screen.CardSettingsMenu ->
                        if (menu.containerId == payload.containerId) menu.setCardName(player, payload.name)
                    is damien.nodeworks.screen.TransferCardMenu ->
                        if (menu.containerId == payload.containerId) menu.setCardName(player, payload.name)
                }
            }
        }

        registrar.playToServer(CancelCraftPayload.TYPE, CancelCraftPayload.CODEC) { payload, context ->
            context.enqueueWork {
                val player = context.player()
                val level = player.level() as? ServerLevel ?: return@enqueueWork
                if (!player.blockPosition().closerThan(payload.pos, 8.0)) return@enqueueWork
                val entity = level.getBlockEntity(payload.pos) as? damien.nodeworks.block.entity.CraftingCoreBlockEntity ?: return@enqueueWork
                entity.cancelJob()
            }
        }

        registrar.playToServer(damien.nodeworks.network.GrappleReleasePayload.TYPE, damien.nodeworks.network.GrappleReleasePayload.CODEC) { _, context ->
            context.enqueueWork {
                damien.nodeworks.item.GrappleBeamSessions.release(context.player())
            }
        }

        registrar.playToServer(damien.nodeworks.network.GrappleAdjustRopePayload.TYPE, damien.nodeworks.network.GrappleAdjustRopePayload.CODEC) { payload, context ->
            context.enqueueWork {
                val player = context.player()
                val hook = damien.nodeworks.item.GrappleBeamSessions.current(player) ?: return@enqueueWork
                if (hook.ropeLength < 0.0) return@enqueueWork
                // 0.5 blocks per scroll tick is a comfortable speed.
                // Sign convention depends on anchor type:
                //   block:  scroll up reels the player in (shorter rope)
                //   entity: scroll up pushes the held entity AWAY
                //           (longer rope), physics-gun convention.
                // Floor also depends on anchor type: blocks floor at
                // 2.0 (outside the auto-release radius), entities at
                // GrappleBeamPhysics.ENTITY_MIN_ROPE_LENGTH so a held
                // entity stays at arm's length.
                val delta = payload.deltaScrollTicks.toDouble() * 0.5
                val isEntity = hook.attachedEntityId != 0
                val minRope = if (isEntity) {
                    damien.nodeworks.item.GrappleBeamPhysics.ENTITY_MIN_ROPE_LENGTH
                } else {
                    2.0
                }
                val ropeDelta = if (isEntity) delta else -delta
                hook.ropeLength = (hook.ropeLength + ropeDelta).coerceIn(minRope, hook.maxRange)
            }
        }

        registrar.playToServer(DismissCpuFailurePayload.TYPE, DismissCpuFailurePayload.CODEC) { payload, context ->
            context.enqueueWork {
                val player = context.player()
                val level = player.level() as? ServerLevel ?: return@enqueueWork
                if (!player.blockPosition().closerThan(payload.pos, 8.0)) return@enqueueWork
                val entity = level.getBlockEntity(payload.pos) as? damien.nodeworks.block.entity.CraftingCoreBlockEntity ?: return@enqueueWork
                entity.lastFailureReason = ""
            }
        }

        registrar.playToServer(CraftPreviewRequestPayload.TYPE, CraftPreviewRequestPayload.CODEC) { payload, context ->
            context.enqueueWork {
                val player = context.player()
                // Gate the preview to players who actually have the Diagnostic
                // menu open at the exact network position they're previewing.
                // Without this gate any client could spam network discoveries
                // for arbitrary positions and force expensive planner runs.
                val menu = player.containerMenu
                if (menu !is damien.nodeworks.screen.DiagnosticMenu) return@enqueueWork
                if (menu.containerId != payload.containerId) return@enqueueWork
                if (menu.clickedPos != payload.networkPos) return@enqueueWork
                // Per-player request throttle, 2 ticks (~10 req/sec). Caps
                // hostile spam from a modified client. Null-check rather than
                // a Long.MIN_VALUE sentinel since `now - Long.MIN_VALUE`
                // overflows and would drop the first packet after login.
                val now = (player.level() as? ServerLevel)?.server?.tickCount?.toLong() ?: 0L
                val last = diagnosticPreviewLastTick[player.uuid]
                if (last != null && now - last < 2) return@enqueueWork
                diagnosticPreviewLastTick[player.uuid] = now

                val level = player.level() as? ServerLevel ?: return@enqueueWork
                val snapshot = damien.nodeworks.network.NetworkDiscovery.discoverNetwork(level, payload.networkPos)
                val tree = damien.nodeworks.script.CraftTreeBuilder.buildCraftTree(
                    payload.itemId, 1, level, snapshot,
                    componentsPatch = payload.componentsPatch,
                )
                val serverPlayer = player as? net.minecraft.server.level.ServerPlayer ?: return@enqueueWork
                val packet = net.minecraft.network.protocol.common.ClientboundCustomPayloadPacket(CraftPreviewResponsePayload(payload.containerId, tree))
                serverPlayer.connection.send(packet)
            }
        }

        registrar.playToServer(
            damien.nodeworks.network.ProcessingSetGhostClickPayload.TYPE,
            damien.nodeworks.network.ProcessingSetGhostClickPayload.CODEC,
        ) { payload, context ->
            context.enqueueWork {
                val player = context.player()
                val menu = player.containerMenu
                if (menu is damien.nodeworks.screen.ProcessingSetScreenHandler && menu.containerId == payload.containerId &&
                    (payload.button == 0 || payload.button == 1)
                ) {
                    menu.applyGhostClick(payload.index, payload.isOutput, payload.button == 1)
                }
            }
        }

        registrar.playToServer(SetProcessingApiSlotPayload.TYPE, SetProcessingApiSlotPayload.CODEC) { payload, context ->
            context.enqueueWork {
                val player = context.player()
                val menu = player.containerMenu
                if (menu is damien.nodeworks.screen.ProcessingSetScreenHandler && menu.containerId == payload.containerId) {
                    menu.setSlotFromStack(payload.slotIndex, payload.stack)
                }
            }
        }

        registrar.playToServer(
            damien.nodeworks.network.SetProcessingApiSlotTagPayload.TYPE,
            damien.nodeworks.network.SetProcessingApiSlotTagPayload.CODEC,
        ) { payload, context ->
            context.enqueueWork {
                val player = context.player()
                val menu = player.containerMenu
                if (menu is damien.nodeworks.screen.ProcessingSetScreenHandler && menu.containerId == payload.containerId) {
                    menu.setInputTag(payload.slotIndex, payload.tagId.takeIf { it.isNotEmpty() })
                }
            }
        }

        registrar.playToServer(
            damien.nodeworks.network.SetStorageMeterTargetPayload.TYPE,
            damien.nodeworks.network.SetStorageMeterTargetPayload.CODEC,
        ) { payload, context ->
            context.enqueueWork {
                val player = context.player()
                val menu = player.containerMenu
                if (menu is damien.nodeworks.screen.StorageMeterMenu && menu.containerId == payload.containerId) {
                    val level = player.level() as? ServerLevel ?: return@enqueueWork
                    val be = level.getBlockEntity(menu.devicePos) as? damien.nodeworks.block.entity.StorageMeterBlockEntity
                        ?: return@enqueueWork
                    be.target = if (payload.stack.isEmpty) net.minecraft.world.item.ItemStack.EMPTY
                                else payload.stack.copyWithCount(1)
                    menu.broadcastChanges()
                }
            }
        }

        registrar.playToServer(
            damien.nodeworks.network.SetCraftRequesterTargetPayload.TYPE,
            damien.nodeworks.network.SetCraftRequesterTargetPayload.CODEC,
        ) { payload, context ->
            context.enqueueWork {
                val player = context.player()
                val menu = player.containerMenu
                if (menu is damien.nodeworks.screen.CraftRequesterMenu && menu.containerId == payload.containerId) {
                    val level = player.level() as? ServerLevel ?: return@enqueueWork
                    val be = level.getBlockEntity(menu.devicePos) as? damien.nodeworks.block.entity.CraftRequesterBlockEntity
                        ?: return@enqueueWork
                    be.target = if (payload.stack.isEmpty) net.minecraft.world.item.ItemStack.EMPTY
                                else payload.stack.copyWithCount(1)
                    menu.broadcastChanges()
                }
            }
        }

        // S2C payloads
        registrar.playToClient(TerminalLogPayload.TYPE, TerminalLogPayload.CODEC) { payload, context ->
            context.enqueueWork {
                TerminalLogBuffer.addLog(payload.terminalPos, payload.message, payload.isError)
                if (payload.isError) {
                    val player = net.minecraft.client.Minecraft.getInstance().player
                    val menu = player?.containerMenu
                    if (menu is damien.nodeworks.screen.DiagnosticMenu) {
                        menu.addError(payload.terminalPos, payload.message)
                    }
                }
            }
        }
        registrar.playToClient(InventorySyncPayload.TYPE, InventorySyncPayload.CODEC) { payload, context ->
            context.enqueueWork {
                damien.nodeworks.screen.InventoryTerminalScreen.liveScreen()?.repo?.handleUpdate(payload)
            }
        }
        registrar.playToClient(BufferSyncPayload.TYPE, BufferSyncPayload.CODEC) { payload, context ->
            context.enqueueWork {
                val player = net.minecraft.client.Minecraft.getInstance().player ?: return@enqueueWork
                val menu = player.containerMenu
                if (menu is damien.nodeworks.screen.CraftingCoreMenu && menu.containerId == payload.containerId) {
                    menu.clientBufferContents = payload.entries
                }
            }
        }

        registrar.playToClient(CpuFailurePayload.TYPE, CpuFailurePayload.CODEC) { payload, context ->
            context.enqueueWork {
                val player = net.minecraft.client.Minecraft.getInstance().player ?: return@enqueueWork
                val menu = player.containerMenu
                if (menu is damien.nodeworks.screen.CraftingCoreMenu && menu.containerId == payload.containerId) {
                    menu.lastFailureReason = payload.reason
                }
            }
        }

        registrar.playToClient(CraftRequestErrorPayload.TYPE, CraftRequestErrorPayload.CODEC) { payload, context ->
            context.enqueueWork {
                damien.nodeworks.screen.InventoryTerminalScreen.liveScreen()?.setCraftError(payload.message)
            }
        }

        registrar.playToClient(InvTerminalNetworkPayload.TYPE, InvTerminalNetworkPayload.CODEC) { payload, context ->
            context.enqueueWork {
                val player = net.minecraft.client.Minecraft.getInstance().player ?: return@enqueueWork
                val menu = player.containerMenu
                if (menu is damien.nodeworks.screen.InventoryTerminalMenu && menu.containerId == payload.containerId) {
                    menu.networkId = runCatching { java.util.UUID.fromString(payload.networkId) }.getOrNull()
                    damien.nodeworks.screen.InventoryTerminalScreen.liveScreen()?.onNetworkSynced()
                }
            }
        }

        registrar.playToClient(
            damien.nodeworks.network.PortableConnectionStatusPayload.TYPE,
            damien.nodeworks.network.PortableConnectionStatusPayload.CODEC,
        ) { payload, context ->
            context.enqueueWork {
                val player = net.minecraft.client.Minecraft.getInstance().player ?: return@enqueueWork
                val menu = player.containerMenu
                if (menu is damien.nodeworks.screen.InventoryTerminalMenu && menu.containerId == payload.containerId) {
                    menu.connectionStatus = damien.nodeworks.screen.PortableConnectionStatus.fromOrdinal(payload.statusOrdinal)
                }
            }
        }

        registrar.playToClient(DebugCraftingCorePayload.TYPE, DebugCraftingCorePayload.CODEC) { _, context ->
            context.enqueueWork {
                damien.nodeworks.command.DebugScreens.openCraftingCore()
            }
        }

        registrar.playToClient(DebugInventoryTerminalPayload.TYPE, DebugInventoryTerminalPayload.CODEC) { _, context ->
            context.enqueueWork {
                damien.nodeworks.command.DebugScreens.openInventoryTerminal()
            }
        }

        registrar.playToClient(CraftingCpuTreePayload.TYPE, CraftingCpuTreePayload.CODEC) { payload, context ->
            context.enqueueWork {
                val player = net.minecraft.client.Minecraft.getInstance().player ?: return@enqueueWork
                val menu = player.containerMenu
                if (menu is damien.nodeworks.screen.CraftingCoreMenu && menu.containerId == payload.containerId) {
                    menu.craftTree = payload.tree
                    menu.activeNodeIds = payload.activeNodeIds.toSet()
                    menu.completedNodeIds = payload.completedNodeIds.toSet()
                }
            }
        }

        registrar.playToClient(CraftPreviewResponsePayload.TYPE, CraftPreviewResponsePayload.CODEC) { payload, context ->
            context.enqueueWork {
                val player = net.minecraft.client.Minecraft.getInstance().player ?: return@enqueueWork
                val menu = player.containerMenu
                if (menu is damien.nodeworks.screen.DiagnosticMenu && menu.containerId == payload.containerId) {
                    menu.craftTree = payload.tree
                }
            }
        }

        registrar.playToClient(CraftQueueSyncPayload.TYPE, CraftQueueSyncPayload.CODEC) { payload, context ->
            context.enqueueWork {
                val screen = damien.nodeworks.screen.InventoryTerminalScreen.liveScreen() ?: return@enqueueWork
                if (screen.menu.containerId == payload.containerId) screen.handleQueueSync(payload)
            }
        }

        registrar.playToClient(ServerPolicySyncPayload.TYPE, ServerPolicySyncPayload.CODEC) { payload, context ->
            context.enqueueWork {
                damien.nodeworks.script.ClientServerPolicy.update(
                    payload.enabledModules,
                    payload.disabledMethods,
                    payload.networkControllerChunkLoading,
                    payload.grappleMaxDistance,
                    payload.grappleEntities,
                )
            }
        }

        registrar.playToClient(NetworkIdBatchPayload.TYPE, NetworkIdBatchPayload.CODEC) { payload, context ->
            context.enqueueWork {
                val level = net.minecraft.client.Minecraft.getInstance().level ?: return@enqueueWork
                for (pos in payload.positions) {
                    if (!level.isLoaded(pos)) continue
                    val be = level.getBlockEntity(pos) as? damien.nodeworks.network.Connectable ?: continue
                    be.networkId = payload.newId
                    damien.nodeworks.network.NetworkSettingsRegistry.notifyBlockSynced(pos)
                }
            }
        }

        registrar.playToClient(
            damien.nodeworks.network.DiagnosticTopologyChunkPayload.TYPE,
            damien.nodeworks.network.DiagnosticTopologyChunkPayload.CODEC,
        ) { payload, context ->
            context.enqueueWork {
                val player = net.minecraft.client.Minecraft.getInstance().player ?: return@enqueueWork
                val menu = player.containerMenu as? damien.nodeworks.screen.DiagnosticMenu ?: return@enqueueWork
                menu.appendTopologyChunk(payload.blocks, payload.isLast)
            }
        }

        registrar.playToClient(
            damien.nodeworks.network.DiagnosticProcessingApisChunkPayload.TYPE,
            damien.nodeworks.network.DiagnosticProcessingApisChunkPayload.CODEC,
        ) { payload, context ->
            context.enqueueWork {
                val player = net.minecraft.client.Minecraft.getInstance().player ?: return@enqueueWork
                val menu = player.containerMenu as? damien.nodeworks.screen.DiagnosticMenu ?: return@enqueueWork
                menu.appendProcessingApisChunk(payload.apis, payload.isLast)
            }
        }

        registrar.playToClient(
            damien.nodeworks.network.ProcessingHandlerStateSyncPayload.TYPE,
            damien.nodeworks.network.ProcessingHandlerStateSyncPayload.CODEC,
        ) { payload, context ->
            context.enqueueWork {
                val player = net.minecraft.client.Minecraft.getInstance().player ?: return@enqueueWork
                val menu = player.containerMenu as? damien.nodeworks.screen.ProcessingHandlerMenu ?: return@enqueueWork
                if (menu.devicePos != payload.data.pos) return@enqueueWork
                menu.applyStateSync(payload.data)
            }
        }

        registrar.playToClient(
            damien.nodeworks.network.MultiProcessingHandlerStateSyncPayload.TYPE,
            damien.nodeworks.network.MultiProcessingHandlerStateSyncPayload.CODEC,
        ) { payload, context ->
            context.enqueueWork {
                val player = net.minecraft.client.Minecraft.getInstance().player ?: return@enqueueWork
                val menu = player.containerMenu as? damien.nodeworks.screen.MultiProcessingHandlerMenu ?: return@enqueueWork
                if (menu.devicePos != payload.data.pos) return@enqueueWork
                menu.applyStateSync(payload.data)
            }
        }
    }

    private fun onServerTick(event: ServerTickEvent.Post) {
        tickCount++
        NeoForgeTerminalPackets.tickAll(event.server, tickCount)
        damien.nodeworks.script.ResumeScheduler.tick(tickCount)
        for (cache in damien.nodeworks.script.NetworkInventoryCache.getAll()) {
            cache.tick()
        }
        damien.nodeworks.script.NetworkInventoryCache.evictOrphans(tickCount.toLong())
        damien.nodeworks.platform.PlatformServices.storage.tickAgedCopies()
        damien.nodeworks.script.NetworkRateLimits.evictIdle(tickCount.toLong())
        // One slice of the variant hash memo's sweep, so it progresses on a quiet network
        // and never has to walk the whole memo in one go.
        damien.nodeworks.script.BufferKey.sweepSlice()
        damien.nodeworks.block.entity.TransferCardTicker.tickAll(event.server.allLevels)
        for (level in event.server.allLevels) {
            damien.nodeworks.script.MonitorUpdateHelper.tick(level, tickCount)
        }
        tickGrappleSessions(event.server)
        // Drain any connectables whose setLevel queued a LOS revalidation this past tick.
        // Deferred because in-line revalidation from setLevel would recurse into
        // level.getBlockEntity for the still-being-registered BE → StackOverflow.
        damien.nodeworks.network.NodeConnectionHelper.drainPendingRevalidations(event.server)
        // Reset NodeConnectionHelper's per-tick propagate-dedup set so the next tick's
        // propagate calls can traverse fresh. Kept here rather than per-level because
        // the dedup is indexed by dimension and clearing once covers all levels.
        damien.nodeworks.network.NodeConnectionHelper.clearTickDedup()
    }

    /** Drives the Grapple Beam pull for every active session. Vanilla's
     *  `onUseTick` path would slow the player to 0.2x movement (the bow draw),
     *  so the item doesn't enter the using-item state and the server runs the
     *  pull from here instead. Sessions self-evict when the hook entity is
     *  gone, the player no longer holds a Grapple Beam, or
     *  [damien.nodeworks.item.GrappleBeamPhysics.applyPullTick] returns false
     *  (out-of-range auto-release). */
    private fun tickGrappleSessions(server: net.minecraft.server.MinecraftServer) {
        val snapshot = damien.nodeworks.item.GrappleBeamSessions.snapshot()
        if (snapshot.isEmpty()) return
        for ((uuid, hookId) in snapshot) {
            val player = server.playerList.getPlayer(uuid)
            if (player == null) {
                damien.nodeworks.item.GrappleBeamSessions.clearForPlayer(uuid)
                continue
            }
            val level = player.level() as? ServerLevel ?: continue
            val hook = level.getEntity(hookId) as? damien.nodeworks.entity.GrappleBeamHookEntity
            if (hook == null || hook.isRemoved) {
                damien.nodeworks.item.GrappleBeamSessions.release(player)
                continue
            }
            val stillHolding = player.mainHandItem.item is damien.nodeworks.item.GrappleBeamItem ||
                player.offhandItem.item is damien.nodeworks.item.GrappleBeamItem
            if (!stillHolding) {
                damien.nodeworks.item.GrappleBeamSessions.release(player)
                continue
            }
            val keepAlive = damien.nodeworks.item.GrappleBeamPhysics.applyPullTick(player, hook)
            if (!keepAlive) damien.nodeworks.item.GrappleBeamSessions.release(player)
        }
    }

    private fun onRegisterCommands(event: net.neoforged.neoforge.event.RegisterCommandsEvent) {
        damien.nodeworks.command.NwDebugCommand.register(event.dispatcher)
        damien.nodeworks.command.NodeworksCommand.register(event.dispatcher)
    }

    private fun onServerStarting(event: net.neoforged.neoforge.event.server.ServerStartingEvent) {
        // Hand the server's registry access to the id-only matchesFilter
        // overload so legacy callers can still resolve component-bearing
        // rules like `minecraft:potion[minecraft:potion_contents={...}]`.
        damien.nodeworks.script.CardHandle.setFallbackRegistries(event.server.registryAccess())
    }

    private fun onServerStopping(event: net.neoforged.neoforge.event.server.ServerStoppingEvent) {
        damien.nodeworks.script.ResumeScheduler.onServerStop()
        damien.nodeworks.script.CraftingRecipeCache.clear()
        // Drop the block-handler index. Entries are repopulated on chunk
        // load via ProcessingHandlerBlockEntity.setLevel, so a fresh index
        // is the right starting state for the next world load.
        damien.nodeworks.script.cpu.BlockHandlerRegistry.reset()
        damien.nodeworks.script.cpu.HandlerReservations.reset()
        damien.nodeworks.script.CraftingHelper.clearActiveSerialJobs()
        // Shared stock copies belong to this world's storages.
        damien.nodeworks.platform.PlatformServices.storage.clearAgedCopies()
        // Drop cached SavedData handles, a restart in the same JVM (integrated server quit+rejoin)
        // must re-resolve them against the freshly loaded level.dataStorage.
        damien.nodeworks.network.NodeConnectionHelper.clearServerCaches()
        // Wipe chunk-load refcounts, each controller's setLevel on the next run will
        // re-claim, rebuilding the map from scratch against a fresh level.
        damien.nodeworks.network.ChunkForceLoadManager.clearAll()
        // Drop per-network rate-limit budgets so a quit-and-rejoin doesn't carry
        // stale tick counters into the new session.
        damien.nodeworks.script.NetworkRateLimits.clearAll()
        damien.nodeworks.network.NetworkIds.clearRetired()
        damien.nodeworks.block.entity.TransferCardTicker.clear()
    }

    private fun onPlayerDisconnect(event: net.neoforged.neoforge.event.entity.player.PlayerEvent.PlayerLoggedOutEvent) {
        damien.nodeworks.item.NetworkWrenchItem.clearSelection(event.entity.uuid)
        diagnosticPreviewLastTick.remove(event.entity.uuid)
        deviceSettingsLastTick.remove(event.entity.uuid)
        damien.nodeworks.item.GrappleBeamSessions.clearForPlayer(event.entity.uuid)
        damien.nodeworks.screen.InvTerminalChannelPrefs.clear(event.entity.uuid)
    }

    private fun onRightClickBlock(event: net.neoforged.neoforge.event.entity.player.PlayerInteractEvent.RightClickBlock) {
        val result = damien.nodeworks.item.SoulSandInteraction.onUseItemOnBlock(
            event.entity, event.level, event.pos, event.itemStack
        )
        if (result != net.minecraft.world.InteractionResult.PASS) {
            event.cancellationResult = result
            event.isCanceled = true
        }
    }

    // Opts our recipe types into the server → client sync. Vanilla 26.1 only
    // syncs a narrow set (smelting, stonecutter, etc.) for display purposes.
    // Without this call the client's RecipeMap has our type key but no
    // entries, so JEI + GuideME can't find the recipe even though gameplay
    // (which goes through the server) works fine.
    //
    // Also pushes the script-sandbox policy snapshot ([ServerPolicySyncPayload])
    // so the client's autocomplete can hide methods the server has disabled.
    //
    // Fires on every player join AND on `/reload`, so both the recipe cache
    // and the policy mirror stay current across datapack reloads.
    private fun onDatapackSync(event: net.neoforged.neoforge.event.OnDatapackSyncEvent) {
        event.sendRecipes(damien.nodeworks.registry.ModRecipeTypes.SOUL_SAND_INFUSION)
        val policy = damien.nodeworks.script.ServerPolicy.current
        val payload = ServerPolicySyncPayload(
            policy.enabledModules,
            policy.disabledMethods,
            policy.networkControllerChunkLoading,
            policy.grappleMaxDistance,
            policy.grappleEntities,
        )
        // event.player is non-null on join, null on /reload (broadcast). Iterate
        // getRelevantPlayers() which covers both cases without branching. The
        // event API returns a Stream<ServerPlayer>, not Iterable.
        event.relevantPlayers.forEach { p ->
            net.neoforged.neoforge.network.PacketDistributor.sendToPlayer(p, payload)
        }
    }

    /** Snapshot the server config into [damien.nodeworks.script.ServerPolicy] whenever
     *  the file is loaded or reloaded. Filters by spec identity so other mods'
     *  config events on the same bus don't trigger a snapshot of the wrong spec.
     *
     *  Skips [ModConfigEvent.Unloading] (fires on server stop) because the config
     *  values are already invalidated by then and `.get()` throws. We don't need
     *  to re-snapshot on the way down anyway, the in-memory [ServerPolicy] gets
     *  reset by the next server start before any script runs. */
    private fun onConfigEvent(event: ModConfigEvent) {
        if (event is ModConfigEvent.Unloading) return
        if (event.config.spec !== damien.nodeworks.config.NodeworksServerConfig.SPEC) return
        val newSettings = damien.nodeworks.config.NodeworksServerConfig.snapshot()
        damien.nodeworks.script.ServerPolicy.update(newSettings)
        // Push the new sandbox snapshot to any players currently online. On
        // initial Loading the server isn't up yet (currentServer is null) and
        // OnDatapackSyncEvent will deliver the snapshot when each player joins;
        // on Reloading we broadcast so the editor's autocomplete refreshes
        // without needing a re-log.
        net.neoforged.neoforge.server.ServerLifecycleHooks.getCurrentServer()?.let { server ->
            val payload = ServerPolicySyncPayload(
                newSettings.enabledModules,
                newSettings.disabledMethods,
                newSettings.networkControllerChunkLoading,
                newSettings.grappleMaxDistance,
                newSettings.grappleEntities,
            )
            for (p in server.playerList.players) {
                net.neoforged.neoforge.network.PacketDistributor.sendToPlayer(p, payload)
            }
        }
        logger.info(
            "Nodeworks server config loaded: topLevelSoftAbort={}ms callbackSoftAbort={}ms localTickBudget={}ms globalTickBudget={}ms instructionsPerCheck={} maxItemMoveCalls={} maxPlacements={} maxRedstoneWrites={} maxVariableWrites={} maxPrints={} maxErrorLogs={} maxItemsMovedPerTick={} maxItemsPerPresetRun={} maxItemMoveMs={} maxCallbacksPerKind={}",
            newSettings.topLevelSoftAbortMs,
            newSettings.callbackSoftAbortMs,
            newSettings.localTickBudgetMs,
            newSettings.globalTickBudgetMs,
            newSettings.instructionsPerWallClockCheck,
            newSettings.maxItemMoveCallsPerTick,
            newSettings.maxPlacementsPerTick,
            newSettings.maxRedstoneWritesPerTick,
            newSettings.maxVariableWritesPerTick,
            newSettings.maxPrintsPerTick,
            newSettings.maxErrorLogsPerTick,
            newSettings.maxItemsMovedPerTickPerNetwork,
            newSettings.maxItemsPerPresetRun,
            newSettings.maxItemMoveMsPerTickPerNetwork,
            newSettings.maxCallbacksPerKind,
        )
    }

    /**
     * Force-close any open menu that's bound to a block being broken so a second
     * player mining the block while the first has its GUI open kicks the first
     * out instead of leaving them interacting with a ghost menu. Mirrors how
     * vanilla Chest does it (its `stillValid` checks the block survives), but
     * we need it event-driven because most of our menus implement only a
     * range-based `stillValid`, and `stillValid` isn't called every tick anyway.
     *
     * Iterates [ServerLevel.players()] each break, but the body is a cheap
     * `containerMenu is BlockBackedMenu && pos == backingPos` check so the cost
     * stays proportional to number of players, not menus.
     */
    private fun onBlockBreak(event: BreakBlockEvent) {
        // BreakBlockEvent fires on both sides in 26.1.2.30+, so guard on
        // ServerLevel to avoid running the close once per tick on each client
        // alongside the server. Closing on the server is sufficient, the menu's
        // server-side close packet drives the client's exit.
        val level = event.level as? ServerLevel ?: return
        val pos = event.pos
        for (player in level.players()) {
            val menu = player.containerMenu
            if (menu is damien.nodeworks.screen.BlockBackedMenu && menu.blockBackingPos == pos) {
                player.closeContainer()
            }
        }
    }
}

class NeoForgeModStateService : ModStateService {
    override val tickCount: Long get() = Nodeworks.tickCount

    override fun isModLoaded(modId: String): Boolean = net.neoforged.fml.ModList.get().isLoaded(modId)

    override fun isScriptRunning(level: ServerLevel, pos: BlockPos): Boolean {
        return NeoForgeTerminalPackets.getEngine(level, pos)?.isRunning() == true
    }

    override fun stopScript(level: ServerLevel, pos: BlockPos) {
        NeoForgeTerminalPackets.stopEngine(level, pos)
    }

    override fun startScript(level: ServerLevel, pos: BlockPos) {
        NeoForgeTerminalPackets.startEngine(level, pos)
    }

    override fun registerPendingAutoRun(level: ServerLevel, pos: BlockPos) {
        NeoForgeTerminalPackets.registerPendingAutoRun(level, pos)
    }

    override fun findAnyEngine(
        level: ServerLevel,
        terminalPositions: List<BlockPos>,
        overrideDimension: net.minecraft.resources.ResourceKey<net.minecraft.world.level.Level>?,
    ): Any? {
        return NeoForgeTerminalPackets.findAnyEngine(level, terminalPositions, overrideDimension)
    }

    override fun findProcessingEngine(
        level: ServerLevel,
        terminalPositions: List<BlockPos>,
        cardName: String,
        overrideDimension: net.minecraft.resources.ResourceKey<net.minecraft.world.level.Level>?,
        api: damien.nodeworks.block.entity.ProcessingStorageBlockEntity.ProcessingApiInfo?,
    ): Any? {
        return NeoForgeTerminalPackets.findEngineWithHandler(level, terminalPositions, cardName, overrideDimension, api)
    }

    override fun getScriptEngine(level: ServerLevel, pos: BlockPos): Any? {
        return NeoForgeTerminalPackets.getEngine(level, pos)
    }
}

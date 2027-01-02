package app.showshin.patches.chesscom.train

import app.morphe.patcher.extensions.InstructionExtensions.addInstructions
import app.morphe.patcher.extensions.InstructionExtensions.instructions
import app.morphe.patcher.extensions.InstructionExtensions.replaceInstruction
import app.morphe.patcher.patch.PatchException
import app.morphe.patcher.patch.bytecodePatch
import app.showshin.patches.chesscom.misc.settings.settingsPatch
import app.showshin.patches.chesscom.shared.Constants
import app.showshin.patches.chesscom.shared.markFeaturePatched
import com.android.tools.smali.dexlib2.Opcode
import com.android.tools.smali.dexlib2.iface.ClassDef
import com.android.tools.smali.dexlib2.iface.Method
import com.android.tools.smali.dexlib2.iface.instruction.FiveRegisterInstruction
import com.android.tools.smali.dexlib2.iface.instruction.OneRegisterInstruction
import com.android.tools.smali.dexlib2.iface.instruction.ReferenceInstruction
import com.android.tools.smali.dexlib2.iface.instruction.RegisterRangeInstruction
import com.android.tools.smali.dexlib2.iface.instruction.TwoRegisterInstruction
import com.android.tools.smali.dexlib2.iface.reference.FieldReference
import com.android.tools.smali.dexlib2.iface.reference.MethodReference
import com.android.tools.smali.dexlib2.iface.reference.StringReference
import com.android.tools.smali.dexlib2.iface.reference.TypeReference

private const val TRAIN_HUB = "${Constants.EXTENSION_PACKAGE}/train/TrainHub;"
private const val NATIVE_BRIDGE = "${Constants.EXTENSION_PACKAGE}/train/NativeTrainBridge;"
private const val HOME_VIEW_MODEL = "Lcom/chess/home/HomeViewModel;"
private const val NAV_TAB = "Lcom/chess/navigationinterface/NavigationFragmentHomeTab;"
private const val TRAIN_TAB = "Lcom/chess/navigationinterface/NavigationFragmentHomeTab\$Train;"
private const val TRAIN_ELIGIBILITY = "Lcom/chess/features/train/TrainEligibilityImpl;"
private const val TRAIN_GAME = "Lcom/chess/features/train/api/TrainGame;"
private const val LOGIN_DATA = "Lcom/chess/net/model/LoginData;"
private const val CONTINUATION = "Lkotlin/coroutines/jvm/internal/ContinuationImpl;"

@Suppress("unused")
val trainHubPatch = bytecodePatch(
    name = "Showshin Train",
    description = "Unlocks Chess.com's native Train screen and practice modes when your real " +
        "Chess.com plan is not Diamond (checked on launch, or override in Settings), keeping " +
        "Chess.com's own stats and Coach UI while feeding weighted-random forgetting-curve " +
        "challenges from your Game Review mistakes, offline Lichess puzzles, and built-in drills.",
) {
    compatibleWith(Constants.COMPATIBILITY)

    dependsOn(settingsPatch)

    execute {
        markFeaturePatched("trainHubPatched")

        // 1. Capture HomeViewModel & real (unspoofed) Chess.com subscription status on startup.
        val homeVm = mutableClassDefBy(HOME_VIEW_MODEL)
        homeVm.methods.filter { it.name == "<init>" }.forEach { ctor ->
            ctor.instructions.withIndex()
                .filter { it.value.opcode == Opcode.RETURN_VOID }
                .map { it.index }
                .reversed()
                .forEach { idx ->
                    ctor.addInstructions(
                        idx,
                        "invoke-static/range { p0 .. p0 }, $TRAIN_HUB->onHomeCreated(Ljava/lang/Object;)V",
                    )
                }
        }

        // 2. Keep the Train route from being redirected to Watch on non-experiment accounts.
        val normalizers = mutableListOf<Pair<String, Method>>()
        classDefForEach { classDef ->
            classDef.methods.forEach { method ->
                val returnsTab = method.returnType == NAV_TAB &&
                    method.parameterTypes.map(CharSequence::toString) == listOf(NAV_TAB)
                val touchesTrain = method.implementation?.instructions?.any { instruction ->
                    ((instruction as? ReferenceInstruction)?.reference as? FieldReference)
                        ?.definingClass == TRAIN_TAB
                } == true
                if (returnsTab && touchesTrain) normalizers += classDef.type to method
            }
        }
        if (normalizers.size == 1) {
            val (normType, normMethod) = normalizers.single()
            mutableClassDefBy(normType).methods.first {
                it.name == normMethod.name && it.parameterTypes == normMethod.parameterTypes &&
                    it.returnType == normMethod.returnType
            }.apply {
                if (implementation!!.registerCount - parameterTypes.size >= 1) {
                    addInstructions(
                        0,
                        """
                            invoke-static { p1 }, $TRAIN_HUB->keepsTrainRoute(Ljava/lang/Object;)Z
                            move-result v0
                            if-eqz v0, :morphe_keep_train
                            return-object p1
                            :morphe_keep_train
                            nop
                        """,
                    )
                }
            }
        }

        // 3. Dynamically resolve obfuscated native Train model classes and inject into NativeTrainBridge.
        var repoType: String? = null
        var availType: String? = null
        var nextSuccessType: String? = null
        var accessProType: String? = null
        var ctaRetryType: String? = null
        var trainProgressType: String? = null
        var standingLegacyType: String? = null

        classDefForEach { cls ->
            val t = cls.type
            if (!t.startsWith("Lcom/chess/features/train/")) return@classDefForEach
            if (repoType == null && hasStringInMethod(cls, "<init>", "trainGatewayService")
                && hasStringInMethod(cls, "<init>", "availabilityCache")) {
                repoType = t
            }
            if (availType == null && hasStringInMethod(cls, "toString", "TrainAvailability(availableTypes=")) {
                availType = t
            }
            if (nextSuccessType == null && hasStringInMethod(cls, "toString", "Item(item=")
                && cls.fields.any { it.type == "Lchesscom/train_gateway/v1/TrainItem;" }) {
                nextSuccessType = t
            }
            if (accessProType == null && hasStringInMethod(cls, "toString", "Pro(availableGames=")) {
                accessProType = t
            }
            if (ctaRetryType == null && hasStringInMethod(cls, "toString", "Retry(wayToTrain=")) {
                ctaRetryType = t
            }
            if (trainProgressType == null && hasStringInMethod(cls, "toString", "TrainProgress(xp=")) {
                trainProgressType = t
            }
            if (standingLegacyType == null && hasStringInMethod(cls, "toString", "Legacy(xp=")) {
                standingLegacyType = t
            }
        }

        val resolvedRepo = repoType ?: throw PatchException("TrainRepositoryImpl was not found")
        val resolvedAvail = availType ?: throw PatchException("TrainAvailability class was not found")
        val resolvedNext = nextSuccessType ?: throw PatchException("NextTrainItemResult.Item class was not found")
        val resolvedPro = accessProType ?: throw PatchException("TrainAccess.Pro class was not found")
        val resolvedCta = ctaRetryType ?: throw PatchException("TrainCta.Retry class was not found")
        val resolvedProgress = trainProgressType ?: throw PatchException("TrainProgress class was not found")
        val resolvedLegacy = standingLegacyType ?: throw PatchException("Standing.Legacy class was not found")

        val bridgeCls = mutableClassDefBy(NATIVE_BRIDGE)
        mapOf(
            "clsAvailability" to toJavaName(resolvedAvail),
            "clsNextItemSuccess" to toJavaName(resolvedNext),
            "clsAccessPro" to toJavaName(resolvedPro),
            "clsCtaRetry" to toJavaName(resolvedCta),
            "clsTrainProgress" to toJavaName(resolvedProgress),
            "clsStandingLegacy" to toJavaName(resolvedLegacy),
        ).forEach { (getterName, javaClassName) ->
            val getter = bridgeCls.methods.first { it.name == getterName }
            getter.replaceInstruction(0, "const-string v0, \"$javaClassName\"")
        }

        // 4. Hook TrainEligibilityImpl so native Train tab & all 5 modes are unlocked when Showshin Train is active.
        val eligibility = mutableClassDefBy(TRAIN_ELIGIBILITY)
        eligibility.methods.forEach { method ->
            val params = method.parameterTypes.map(CharSequence::toString)
            val isCoreEligible = method.returnType == "Z" && params.size == 4 &&
                params[0] == "Z" && params[1] == "Z" && params[2] == LOGIN_DATA
            val isGameEligible = method.returnType == "Z" && params == listOf(TRAIN_GAME)
            val isZeroArgBool = method.returnType == "Z" && params.isEmpty() && method.name != "a"
            if (isCoreEligible || isGameEligible || isZeroArgBool) {
                method.addInstructions(
                    0,
                    """
                        move-object/from16 v0, p0
                        invoke-static { v0 }, $TRAIN_HUB->forceEligible(Ljava/lang/Object;)Z
                        move-result v0
                        if-eqz v0, :morphe_orig_elig
                        const/4 v0, 0x1
                        return v0
                        :morphe_orig_elig
                        nop
                    """,
                )
            }
        }

        // 5. Hook TrainRepositoryImpl: access, availability, getNextTrainItem, submitMove.
        val repo = mutableClassDefBy(resolvedRepo)

        val getAccess = repo.methods.firstOrNull { m ->
            m.returnType == "Ljava/lang/Object;" &&
                m.parameterTypes.map(CharSequence::toString) == listOf(CONTINUATION) &&
                methodHasString(m, "not_found")
        } ?: throw PatchException("TrainRepositoryImpl.getTrainAccess was not found")

        val getAvailability = repo.methods.firstOrNull { m ->
            m.returnType == "Ljava/lang/Object;" &&
                m.parameterTypes.map(CharSequence::toString) == listOf(CONTINUATION) &&
                m != getAccess &&
                m.implementation?.instructions?.any { ins ->
                    ((ins as? ReferenceInstruction)?.reference as? FieldReference)
                        ?.definingClass == "Lcom/chess/features/train/ui/TrainWayToTrain;"
                } == true
        } ?: throw PatchException("TrainRepositoryImpl.getTrainAvailability was not found")

        val getNextItem = repo.methods.firstOrNull { m ->
            m.returnType == "Ljava/lang/Object;" &&
                m.parameterTypes.map(CharSequence::toString) ==
                listOf(TRAIN_GAME, "Z", "Ljava/lang/String;", CONTINUATION)
        } ?: throw PatchException("TrainRepositoryImpl.getNextTrainItem was not found")

        val submitMove = repo.methods.firstOrNull { m ->
            m.returnType == "Ljava/lang/Object;" &&
                m.parameterTypes.map(CharSequence::toString) ==
                listOf("Ljava/lang/String;", TRAIN_GAME, "Z", "Z", "Z", CONTINUATION)
        } ?: throw PatchException("TrainRepositoryImpl.submitMove was not found")

        getAccess.addInstructions(
            0,
            """
                move-object/from16 v0, p0
                invoke-static { v0 }, $TRAIN_HUB->interceptAccess(Ljava/lang/Object;)Ljava/lang/Object;
                move-result-object v0
                if-eqz v0, :morphe_orig_access
                return-object v0
                :morphe_orig_access
                nop
            """,
        )

        getAvailability.addInstructions(
            0,
            """
                move-object/from16 v0, p0
                invoke-static { v0 }, $TRAIN_HUB->interceptAvailability(Ljava/lang/Object;)Ljava/lang/Object;
                move-result-object v0
                if-eqz v0, :morphe_orig_avail
                return-object v0
                :morphe_orig_avail
                nop
            """,
        )

        getNextItem.addInstructions(
            0,
            """
                move-object/from16 v0, p0
                move-object/from16 v1, p1
                move-object/from16 v2, p3
                invoke-static { v0, v1, v2 }, $TRAIN_HUB->interceptNextItem(Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/String;)Ljava/lang/Object;
                move-result-object v0
                if-eqz v0, :morphe_orig_next
                return-object v0
                :morphe_orig_next
                nop
            """,
        )

        submitMove.addInstructions(
            0,
            """
                move-object/from16 v0, p0
                move-object/from16 v1, p1
                invoke-static { v0, v1 }, $TRAIN_HUB->isSubmitHandled(Ljava/lang/Object;Ljava/lang/String;)Z
                move-result v0
                if-eqz v0, :morphe_orig_submit
                move-object/from16 v0, p1
                move/from16 v1, p3
                invoke-static { v0, v1 }, $TRAIN_HUB->handleSubmitMove(Ljava/lang/String;Z)Ljava/lang/Object;
                move-result-object v0
                return-object v0
                :morphe_orig_submit
                nop
            """,
        )

        // 6. Fix alignment of Chess.com's Train progress strip below the board:
        //    (a) TrainBottomContentKt: give PathPointsBar balanced 8dp vertical margin off the board edge.
        //    (b) SourceGameSelector ("Your Mistake v"): drop redundant horizontal padding so chevron
        //        aligns flush-right with the progress bar (PathPointsBar already pads start).
        //    (c) PathPointsBar: tighten ProgressBar top padding (6dp) and drop invisible bottom overhang
        //        (0dp) so the bar sits cleanly under XP/streak and the level badge stays dead-center.
        val modifierType = "Landroidx/compose/ui/b;"

        classDefByOrNull { it.type == "Lcom/chess/features/train/ui/TrainBottomContentKt;" }?.let { cls ->
            mutableClassDefBy(cls).methods.firstOrNull { methodHasString(it, "onXpBarPosition") }?.let { m ->
                val hit = m.instructions.withIndex().firstOrNull { (_, ins) ->
                    val ref = (ins as? ReferenceInstruction)?.reference as? MethodReference
                    ins.opcode == Opcode.INVOKE_STATIC &&
                        ref?.returnType == modifierType &&
                        ref.parameterTypes.map(CharSequence::toString) == listOf(modifierType, "F", "F", "I")
                }
                if (hit != null) {
                    val five = hit.value as FiveRegisterInstruction
                    m.addInstructions(
                        hit.index,
                        """
                            const/high16 v${five.registerE}, 0x41000000
                            const/4 v${five.registerF}, 0x0
                        """,
                    )
                }
            }
        }

        classDefByOrNull {
            it.type.startsWith("Lcom/chess/features/train/ui/") &&
                it.methods.any { m -> methodHasString(m, "onOpponentClicked") }
        }?.let { cls ->
            mutableClassDefBy(cls).methods.firstOrNull { methodHasString(it, "onOpponentClicked") }?.let { m ->
                val hit = m.instructions.withIndex().firstOrNull { (_, ins) ->
                    val ref = (ins as? ReferenceInstruction)?.reference as? MethodReference
                    ins.opcode == Opcode.INVOKE_STATIC &&
                        ref?.returnType == modifierType &&
                        ref.parameterTypes.map(CharSequence::toString) == listOf("F", "F", modifierType)
                }
                if (hit != null) {
                    val five = hit.value as FiveRegisterInstruction
                    m.addInstructions(hit.index, "const/4 v${five.registerC}, 0x0")
                }
            }
        }

        classDefByOrNull {
            it.type.startsWith("Lcom/chess/features/path/ui/") &&
                it.methods.any { m -> methodHasString(m, "animatedXp") }
        }?.let { cls ->
            mutableClassDefBy(cls).methods.firstOrNull { methodHasString(it, "animatedXp") }?.let { m ->
                val progressIdx = m.instructions.indexOfFirst { ins ->
                    ((ins as? ReferenceInstruction)?.reference as? MethodReference)
                        ?.definingClass == "Lcom/chess/palette/compose/shared/component/ProgressBarKt;"
                }
                if (progressIdx > 0) {
                    val padHit = m.instructions.withIndex()
                        .filter { (idx, ins) ->
                            val ref = (ins as? ReferenceInstruction)?.reference as? MethodReference
                            idx < progressIdx &&
                                ins.opcode == Opcode.INVOKE_STATIC_RANGE &&
                                ref?.returnType == modifierType &&
                                ref.parameterTypes.map(CharSequence::toString) ==
                                listOf(modifierType, "F", "F", "F", "F", "I")
                        }
                        .lastOrNull()
                    if (padHit != null) {
                        val range = padHit.value as RegisterRangeInstruction
                        val rTop = range.startRegister + 2
                        val rBottom = range.startRegister + 4
                        m.addInstructions(
                            padHit.index,
                            """
                                const/high16 v$rTop, 0x40c00000
                                const/16 v$rBottom, 0x0
                            """,
                        )
                    }
                }
            }
        }

        // 7. Shorten the main Train Hub CTA button label to localized "Train" ("Luyện tập") and
        //    randomize across all 5 practice modes (Openings, Blunders, Misses, Strategy, Endgames)
        //    whenever the main CTA is tapped, while keeping explicit category buttons unchanged.
        val wayType = "Lcom/chess/features/train/ui/TrainWayToTrain;"
        var patchedCtaLabel = false
        var patchedCtaClick = false

        classDefForEach { cls ->
            if (!cls.type.startsWith("Lcom/chess/features/")) return@classDefForEach

            // 7a. CTA button text in TrainRootMenuKt's Crossfade lambda (reads TrainCta.Retry ->
            //     TrainWayToTrain.titleResId -> Compose stringResource(Composer, resId)).
            if (!patchedCtaLabel) {
                cls.methods.forEach { m ->
                    if (patchedCtaLabel) return@forEach
                    val insns = m.implementation?.instructions?.toList() ?: return@forEach
                    val wayResIdx = insns.indexOfFirst { ins ->
                        val ref = (ins as? ReferenceInstruction)?.reference as? MethodReference
                        ref?.definingClass == wayType && ref.returnType == "I" && ref.parameterTypes.isEmpty()
                    }
                    if (wayResIdx < 0) return@forEach
                    val instOf = insns.subList(maxOf(0, wayResIdx - 8), wayResIdx).firstOrNull { ins ->
                        ins.opcode == Opcode.INSTANCE_OF &&
                            ((ins as? ReferenceInstruction)?.reference as? TypeReference)?.type == resolvedCta
                    } as? TwoRegisterInstruction ?: return@forEach
                    val ctaReg = instOf.registerB
                    val strResIdx = ((wayResIdx + 1) until minOf(insns.size - 1, wayResIdx + 24)).firstOrNull { i ->
                        val ref = (insns[i] as? ReferenceInstruction)?.reference as? MethodReference
                        insns[i].opcode == Opcode.INVOKE_STATIC &&
                            ref?.returnType == "Ljava/lang/String;" &&
                            ref.parameterTypes.map(CharSequence::toString) == listOf("Landroidx/compose/runtime/a;", "I") &&
                            insns[i + 1].opcode == Opcode.MOVE_RESULT_OBJECT
                    } ?: return@forEach

                    val reg = (insns[strResIdx + 1] as OneRegisterInstruction).registerA
                    if (ctaReg >= 16 || reg >= 16 || ctaReg == reg) return@forEach
                    mutableClassDefBy(cls).methods.first {
                        it.name == m.name && it.parameterTypes == m.parameterTypes && it.returnType == m.returnType
                    }.addInstructions(
                        strResIdx + 2,
                        """
                            invoke-static { v$ctaReg, v$reg }, $TRAIN_HUB->ctaLabel(Ljava/lang/Object;Ljava/lang/String;)Ljava/lang/String;
                            move-result-object v$reg
                        """,
                    )
                    patchedCtaLabel = true
                }
            }

            // 7b. CTA button click in TrainHomeViewModel$consumeEvents$1 (reads TrainCta.Retry.wayToTrain
            //     -> maps to TrainGame -> opens TrainGameActivity). Note: consumeEvents$1 has TWO
            //     TrainWayToTrain -> TrainGame calls (one for explicit category clicks, one for main CTA),
            //     so we must scan ALL occurrences and pick the one preceded by resolvedCta.
            if (!patchedCtaClick && cls.type.startsWith("Lcom/chess/features/train/TrainHomeViewModel$")) {
                cls.methods.forEach { m ->
                    if (patchedCtaClick) return@forEach
                    val insns = m.implementation?.instructions?.toList() ?: return@forEach
                    val mapIdx = insns.withIndex().firstOrNull { (idx, ins) ->
                        val ref = (ins as? ReferenceInstruction)?.reference as? MethodReference
                        idx >= 1 && idx + 1 < insns.size &&
                            ins.opcode == Opcode.INVOKE_STATIC &&
                            ref?.returnType == TRAIN_GAME &&
                            ref.parameterTypes.map(CharSequence::toString) == listOf(wayType) &&
                            insns[idx + 1].opcode == Opcode.MOVE_RESULT_OBJECT &&
                            insns.subList(maxOf(0, idx - 6), idx).any { prev ->
                                ((prev as? ReferenceInstruction)?.reference as? FieldReference)
                                    ?.definingClass == resolvedCta
                            }
                    }?.index ?: return@forEach

                    val reg = (insns[mapIdx + 1] as OneRegisterInstruction).registerA
                    mutableClassDefBy(cls).methods.first {
                        it.name == m.name && it.parameterTypes == m.parameterTypes && it.returnType == m.returnType
                    }.addInstructions(
                        mapIdx + 2,
                        """
                            invoke-static/range { v$reg .. v$reg }, $TRAIN_HUB->randomizeCtaGame(Ljava/lang/Object;)Ljava/lang/Object;
                            move-result-object v$reg
                            check-cast v$reg, $TRAIN_GAME
                        """,
                    )
                    patchedCtaClick = true
                }
            }
        }
        if (!patchedCtaLabel) throw PatchException("Train CTA button text site was not found")
        if (!patchedCtaClick) throw PatchException("Train CTA click handler was not found")

        // 8. Feed 50-game history + Showshin Train practice performance into Chess.com's native
        //    5-axis Chess Personality radar chart (Openings, Tactics, Strategy, Endgames, Time).
        val persRespType = "Lchesscom/stats/v1/GetChessPersonalityResponse;"
        val loadPersLambdaType = "Lcom/chess/features/train/TrainHomeViewModel\$loadChessPersonality\$1;"
        val statsPersLambdaType = "Lcom/chess/features/train/TrainStatsServiceImpl\$getChessPersonality\$2;"

        // 8a. Register live TrainHomeViewModel & its loadChessPersonality() method for live updates.
        classDefByOrNull { it.type == "Lcom/chess/features/train/TrainHomeViewModel;" }?.let { cls ->
            val loaderMethod = cls.methods.firstOrNull { m ->
                m.returnType == "V" && m.parameterTypes.isEmpty() &&
                    m.implementation?.instructions?.any { ins ->
                        ins.opcode == Opcode.NEW_INSTANCE &&
                            ((ins as? ReferenceInstruction)?.reference as? TypeReference)?.type == loadPersLambdaType
                    } == true
            }
            if (loaderMethod != null) {
                val m = mutableClassDefBy(cls).methods.first {
                    it.name == loaderMethod.name && it.parameterTypes.isEmpty() && it.returnType == "V"
                }
                if (m.implementation!!.registerCount in 2..16) {
                    m.addInstructions(
                        0,
                        """
                            const-string v0, "${loaderMethod.name}"
                            invoke-static { p0, v0 }, $TRAIN_HUB->onTrainHomeVm(Ljava/lang/Object;Ljava/lang/String;)V
                        """,
                    )
                }
            }
        }

        // 8b. Skip redundant network fetches on live local radar refreshes (only on fresh entry
        //     label == 0 so coroutine resume CancellationException is never swallowed).
        classDefByOrNull { it.type == statsPersLambdaType }?.let { cls ->
            val labelField = cls.fields.firstOrNull { it.name == "label" && it.type == "I" }
            mutableClassDefBy(cls).methods.firstOrNull { it.name == "invokeSuspend" }?.let { m ->
                if (labelField != null && m.implementation!!.registerCount in 3..16) {
                    m.addInstructions(
                        0,
                        """
                            iget v0, p0, $statsPersLambdaType->${labelField.name}:I
                            if-nez v0, :morphe_orig_pers_net
                            invoke-static {}, $TRAIN_HUB->cachedPersonalityOverride()Ljava/lang/Object;
                            move-result-object v0
                            if-eqz v0, :morphe_orig_pers_net
                            return-object v0
                            :morphe_orig_pers_net
                            nop
                        """,
                    )
                }
            }
        }

        // 8c. Blend 50-game history + Showshin Train practice into GetChessPersonalityResponse.
        val loadPersCls = classDefByOrNull { it.type == loadPersLambdaType }
            ?: throw PatchException("TrainHomeViewModel\$loadChessPersonality\$1 was not found")
        val loadPersMethod = mutableClassDefBy(loadPersCls).methods.firstOrNull { it.name == "invokeSuspend" }
            ?: throw PatchException("loadChessPersonality\$1.invokeSuspend was not found")
        val persInsns = loadPersMethod.implementation?.instructions?.toList()
            ?: throw PatchException("loadChessPersonality\$1.invokeSuspend has no implementation")
        val castHit = persInsns.withIndex().lastOrNull { (_, ins) ->
            ins.opcode == Opcode.CHECK_CAST &&
                ((ins as? ReferenceInstruction)?.reference as? TypeReference)?.type == persRespType
        } ?: throw PatchException("GetChessPersonalityResponse check-cast was not found")
        val persReg = (castHit.value as OneRegisterInstruction).registerA
        loadPersMethod.addInstructions(
            castHit.index + 1,
            """
                invoke-static/range { v$persReg .. v$persReg }, $TRAIN_HUB->interceptPersonality(Ljava/lang/Object;)Ljava/lang/Object;
                move-result-object v$persReg
                check-cast v$persReg, $persRespType
            """,
        )
    }
}

private fun toJavaName(descriptor: String): String =
    descriptor.removePrefix("L").removeSuffix(";").replace('/', '.')

private fun hasStringInMethod(cls: ClassDef, methodName: String, needle: String): Boolean =
    cls.methods.any { it.name == methodName && methodHasString(it, needle) }

private fun methodHasString(method: Method, needle: String): Boolean =
    method.implementation?.instructions?.any { ins ->
        ((ins as? ReferenceInstruction)?.reference as? StringReference)?.string == needle
    } == true

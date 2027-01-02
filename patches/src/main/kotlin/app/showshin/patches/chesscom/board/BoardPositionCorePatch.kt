package app.showshin.patches.chesscom.board

import app.morphe.patcher.extensions.InstructionExtensions.addInstructions
import app.morphe.patcher.patch.PatchException
import app.morphe.patcher.patch.bytecodePatch
import app.showshin.patches.chesscom.shared.Constants
import app.showshin.patches.chesscom.shared.returnString

private const val BOARD_POSITION = "${Constants.EXTENSION_PACKAGE}/board/BoardPosition;"
private const val BOARD_STATE = "Lcom/chess/chessboard/vm/movesinput/CBViewModelStateImpl;"
/** 4.10.23's board state: position in field a. */
private const val BOARD_STATE_41023 = "Lcom/chess/chessboard/vm/movesinput/y;"
private const val OLD_BOARD = "Lcom/chess/chessboard/view/ChessBoardView;"
private const val V2_BOARD = "Lcom/chess/chessboard/v2/ChessBoardView;"

/**
 * Shared position-change hook for both v1 and v2 boards, feeding Stockfish analysis and move speech
 * without duplicating bytecode hooks or requiring Stockfish to be patched.
 */
internal val boardPositionCorePatch = bytecodePatch(
    default = false,
) {
    compatibleWith(Constants.COMPATIBILITY)

    execute {
        val state = mutableClassDefByOrNull(BOARD_STATE)
        val positionType = (state
            ?: mutableClassDefBy(V2_BOARD)).methods.single {
            it.name == "getPosition" && it.parameterTypes.isEmpty()
        }.returnType

        // The position's FEN: the one no-argument String method of its (obfuscated) interface.
        val position = classDefByOrNull { it.type == positionType }
            ?: throw PatchException("The position type $positionType was not found")
        val fen = position.methods.filter {
            it.parameterTypes.isEmpty() && it.returnType == "Ljava/lang/String;" && it.name != "toString"
        }.singleOrNull() ?: throw PatchException("The position's FEN getter was not found")
        mutableClassDefBy(BOARD_POSITION).methods.first { it.name == "fenMethod" }.returnString(fen.name)

        // Every new position reaches BoardPosition: through the older board's view state, and the
        // newer v2 board's own setter.
        if (state != null) {
            state.methods.single {
                it.name != "<init>" && it.returnType == "V" && it.parameterTypes.map { type -> type.toString() } == listOf(positionType)
            }.addInstructions(0, "invoke-static/range { p1 .. p1 }, $BOARD_POSITION->onPosition(Ljava/lang/Object;)V")
        } else {
            // 4.10.23+: the board's state is a plain data class, so hook the board that shows it.
            mutableClassDefBy(OLD_BOARD).methods.single {
                it.name == "setPosition" && it.returnType == "V" &&
                    it.parameterTypes.map { type -> type.toString() } == listOf(BOARD_STATE_41023)
            }.addInstructions(0, "invoke-static/range { p1 .. p1 }, $BOARD_POSITION->onBoardState(Ljava/lang/Object;)V")
        }
        mutableClassDefBy(V2_BOARD).methods.single {
            it.name == "setPosition" && it.parameterTypes.map { type -> type.toString() } == listOf(positionType)
        }.addInstructions(0, "invoke-static/range { p1 .. p1 }, $BOARD_POSITION->onPosition(Ljava/lang/Object;)V")
    }
}

// Copyright 2018 The Alephium Authors
// This file is part of the alephium project.
//
// The library is free software: you can redistribute it and/or modify
// it under the terms of the GNU Lesser General Public License as published by
// the Free Software Foundation, either version 3 of the License, or
// (at your option) any later version.
//
// The library is distributed in the hope that it will be useful,
// but WITHOUT ANY WARRANTY; without even the implied warranty of
// MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the
// GNU Lesser General Public License for more details.
//
// You should have received a copy of the GNU Lesser General Public License
// along with the library. If not, see <http://www.gnu.org/licenses/>.

package org.alephium.flow.validation

import org.alephium.io.{IOError, IOResult}
import org.alephium.protocol.model.{BlockHash, Transaction}
import org.alephium.protocol.vm._
import org.alephium.serde.SerdeError
import org.alephium.util.AVector

// scalastyle:off number.of.types

sealed trait InvalidStatus extends Product {
  val name = productPrefix
}

sealed trait InvalidBlockStatus extends InvalidStatus

sealed trait InvalidHeaderStatus extends InvalidBlockStatus

// TBD: final case object InvalidBlockSize               extends InvalidBlockStatus
final case object InvalidGroup                                      extends InvalidBlockStatus
final case object InvalidGenesisVersion                             extends InvalidHeaderStatus
final case object InvalidGenesisTimeStamp                           extends InvalidHeaderStatus
final case object InvalidGenesisDeps                                extends InvalidHeaderStatus
final case object InvalidGenesisDepStateHash                        extends InvalidHeaderStatus
final case object InvalidGenesisWorkAmount                          extends InvalidHeaderStatus
final case object InvalidGenesisWorkTarget                          extends InvalidHeaderStatus
final case object InvalidBlockVersion                               extends InvalidHeaderStatus
final case object NoIncreasingTimeStamp                             extends InvalidHeaderStatus
final case object EarlierThanLaunchTimeStamp                        extends InvalidHeaderStatus
final case object TooAdvancedTimeStamp                              extends InvalidHeaderStatus
final case object InvalidWorkAmount                                 extends InvalidHeaderStatus
final case object InvalidPoLWWorkAmount                             extends InvalidHeaderStatus
final case object InvalidWorkTarget                                 extends InvalidHeaderStatus
final case object CannotEnablePoLW                                  extends InvalidHeaderStatus
final case object InvalidUncleTimeStamp                             extends InvalidHeaderStatus
final case object InvalidHeaderFlow                                 extends InvalidHeaderStatus
final case object InvalidDepsNum                                    extends InvalidHeaderStatus
final case object InvalidDepsIndex                                  extends InvalidHeaderStatus
final case class MissingDeps(hashes: AVector[BlockHash])            extends InvalidHeaderStatus
final case object InvalidDepStateHash                               extends InvalidHeaderStatus
final case class HeaderIOError(e: IOError)                          extends InvalidHeaderStatus
final case object EmptyTransactionList                              extends InvalidBlockStatus
final case object TooManyTransactions                               extends InvalidBlockStatus
final case object TxGasPriceNonDecreasing                           extends InvalidBlockStatus
final case object TooMuchGasUsed                                    extends InvalidBlockStatus
final case object InvalidCoinbaseFormat                             extends InvalidBlockStatus
final case object InvalidCoinbaseData                               extends InvalidBlockStatus
final case object InvalidCoinbaseReward                             extends InvalidBlockStatus
final case object InvalidCoinbaseLockedAmount                       extends InvalidBlockStatus
final case object InvalidCoinbaseLockupPeriod                       extends InvalidBlockStatus
final case object InvalidTxsMerkleRoot                              extends InvalidBlockStatus
final case object BlockDoubleSpending                               extends InvalidBlockStatus
final case class ExistInvalidTx(t: Transaction, e: InvalidTxStatus) extends InvalidBlockStatus
final case object InvalidFlowDeps                                   extends InvalidBlockStatus
final case object InvalidFlowTxs                                    extends InvalidBlockStatus
final case object InvalidTestnetMiner extends InvalidBlockStatus {
  lazy val errorMessage =
    "The testnet is currently limited to whitelisted miners only. To test miners or pools, please set up a local testnet following the documentation: " +
      "https://github.com/alephium/alephium-stack/tree/master/mining-pool-local-testnet"

  override def toString: String = errorMessage
}
case object InvalidBlockHeight extends InvalidBlockStatus

sealed trait InvalidPoLWStatus                  extends InvalidBlockStatus
case object InvalidPoLWInputUnlockScript        extends InvalidPoLWStatus
case object PoLWUnlockScriptNotTheSame          extends InvalidPoLWStatus
case object InvalidPoLWChangeOutputLockupScript extends InvalidPoLWStatus
case object InvalidPoLWCoinbaseFormat           extends InvalidPoLWStatus
case object InvalidPoLWBeforeRhoneHardFork      extends InvalidPoLWStatus

sealed trait InvalidGhostUncleStatus                          extends InvalidBlockStatus
case object InvalidGhostUnclesBeforeRhoneHardFork             extends InvalidGhostUncleStatus
case object InvalidGhostUncleSize                             extends InvalidGhostUncleStatus
case object UnsortedGhostUncles                               extends InvalidGhostUncleStatus
case object InvalidGhostUncleDeps                             extends InvalidGhostUncleStatus
case object NotGhostUnclesForTheBlock                         extends InvalidGhostUncleStatus
case object GhostUncleHashConflictWithParentHash              extends InvalidGhostUncleStatus
case object GhostUnclesAlreadyUsed                            extends InvalidGhostUncleStatus
final case class GhostUncleDoesNotExist(uncleHash: BlockHash) extends InvalidGhostUncleStatus
case object InvalidGhostUncleMiner                            extends InvalidGhostUncleStatus
final case class DuplicateGhostUncleSinceDanube(uncleHash: BlockHash)
    extends InvalidGhostUncleStatus

object ValidationStatus {
  private[validation] def invalidHeader[T](status: InvalidHeaderStatus): HeaderValidationResult[T] =
    Left(Right(status))
  private[validation] def invalidBlock[T](status: InvalidBlockStatus): BlockValidationResult[T] =
    Left(Right(status))
  private[validation] def invalidTx[T](status: InvalidTxStatus): TxValidationResult[T] =
    Left(Right(status))
  private[validation] def validHeader[T](t: T): HeaderValidationResult[T] = Right(t)
  private[validation] def validBlock[T](t: T): BlockValidationResult[T]   = Right(t)
  private[validation] def validTx[T](t: T): TxValidationResult[T]         = Right(t)

  private[validation] def from[Invalid, T](
      result: IOResult[T]
  ): Either[Either[IOError, Invalid], T] = {
    result match {
      case Right(t)    => Right(t)
      case Left(error) => Left(Left(error))
    }
  }

  @inline private[validation] def fromExeResult[T](
      result: ExeResult[T],
      wrapper: ExeFailure => InvalidTxStatus
  ): TxValidationResult[T] = {
    result match {
      case Right(value)       => validTx(value)
      case Left(Right(error)) => invalidTx(wrapper(error))
      case Left(Left(error)) =>
        error.error match {
          case e: IOError.KeyNotFound => invalidTx(wrapper(UncaughtKeyNotFoundError(e)))
          case e: IOError.Serde       => invalidTx(wrapper(UncaughtSerdeError(e)))
          case e                      => Left(Left(e))
        }
    }
  }

  @inline private[validation] def fromOption[T](
      result: Option[T],
      error: InvalidTxStatus
  ): TxValidationResult[T] = {
    result.toRight(Right(error))
  }

  @scala.annotation.tailrec
  private[validation] def convert(
      t: Transaction,
      x: TxValidationResult[Unit]
  ): BlockValidationResult[Unit] =
    x match {
      case Left(Left(error)) => convert(t, invalidTx(InvalidTxDueToIOError(error)))
      case Left(Right(TxScriptExeFailed(_))) =>
        if (t.contractInputs.isEmpty) {
          Right(())
        } else {
          convert(t, invalidTx(ContractInputsShouldBeEmptyForFailedTxScripts))
        }
      case Left(Right(e)) => Left(Right(ExistInvalidTx(t, e)))
      case Right(t)       => Right(t)
    }
}

sealed trait InvalidTxStatus extends InvalidStatus

final case object InvalidTxVersion                              extends InvalidTxStatus
final case object InvalidNetworkId                              extends InvalidTxStatus
final case object TooManyInputs                                 extends InvalidTxStatus
final case object NoInputs                                      extends InvalidTxStatus
final case object ContractInputForInterGroupTx                  extends InvalidTxStatus
final case object NoOutputs                                     extends InvalidTxStatus
final case object TooManyOutputs                                extends InvalidTxStatus
final case object GeneratedOutputForInterGroupTx                extends InvalidTxStatus
final case object InvalidStartGas                               extends InvalidTxStatus
final case object InvalidGasPrice                               extends InvalidTxStatus
final case object InvalidOutputStats                            extends InvalidTxStatus
final case object DuplicatedInputs                              extends InvalidTxStatus
final case object InvalidInputGroupIndex                        extends InvalidTxStatus
final case object InvalidOutputGroupIndex                       extends InvalidTxStatus
final case object TxDoubleSpending                              extends InvalidTxStatus
final case object TooManyKeysInMultisig                         extends InvalidTxStatus
final case object OutputDataSizeExceeded                        extends InvalidTxStatus
final case object NonExistInput                                 extends InvalidTxStatus
final case object TimeLockedTx                                  extends InvalidTxStatus
final case object InvalidAlphBalance                            extends InvalidTxStatus
final case object InvalidTokenBalance                           extends InvalidTxStatus
final case object BalanceOverFlow                               extends InvalidTxStatus
final case object InvalidWitnessLength                          extends InvalidTxStatus
final case object InvalidPublicKeyHash                          extends InvalidTxStatus
final case object InvalidScriptHash                             extends InvalidTxStatus
final case object InvalidSignature                              extends InvalidTxStatus
final case object TooManyInputSignatures                        extends InvalidTxStatus
final case object TooManyScriptSignatures                       extends InvalidTxStatus
final case object UnexpectedScriptSignatures                    extends InvalidTxStatus
final case object InvalidNumberOfPublicKey                      extends InvalidTxStatus
final case object InvalidP2mpkhUnlockScript                     extends InvalidTxStatus
final case object OutOfGas                                      extends InvalidTxStatus
final case object NotEnoughSignature                            extends InvalidTxStatus
final case object InvalidUnlockScriptType                       extends InvalidTxStatus
final case class InvalidUnlockScript(error: ExeFailure)         extends InvalidTxStatus
final case object CreateContractWithOldId                       extends InvalidTxStatus
final case class WorldStateIOError(error: IOError)              extends InvalidTxStatus
final case object UnexpectedTxScript                            extends InvalidTxStatus
final case class UnlockScriptExeFailed(error: ExeFailure)       extends InvalidTxStatus
final case class TxScriptExeFailed(error: ExeFailure)           extends InvalidTxStatus
final case object ContractInputsShouldBeEmptyForFailedTxScripts extends InvalidTxStatus
final case object InvalidContractInputs                         extends InvalidTxStatus
final case object InvalidGeneratedOutputs                       extends InvalidTxStatus
final case object InvalidRemainingBalancesForFailedScriptTx     extends InvalidTxStatus
final case object InvalidScriptExecutionFlag                    extends InvalidTxStatus
final case object UsingBreakingInstrs                           extends InvalidTxStatus
final case object BlockedContractCall                           extends InvalidTxStatus
case object InvalidLockupScriptPreDanube                        extends InvalidTxStatus
final case class InvalidWebauthnPayload(error: SerdeError)      extends InvalidTxStatus
final case object InvalidP2hmpkHash                             extends InvalidTxStatus
final case class InvalidTxDueToIOError(error: IOError)          extends InvalidTxStatus

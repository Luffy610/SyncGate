import 'package:meta/meta.dart';
import 'package:sg_domain/src/entities.dart';

/// Expected failures, returned in a `Result` and mapped to a localised
/// message by the UI (ADR-0003).
@immutable
sealed class Failure {
  const new();
}

/// PIN rejected. [attemptsLeft] is 0 when the user is locked out.
final class WrongPin extends Failure {
  const new({required this.attemptsLeft, this.lockedFor});

  final int attemptsLeft;

  /// Set when locked out: how long until the next attempt.
  final Duration? lockedFor;
}

final class LockedOut extends Failure {
  const new(this.remaining);

  final Duration remaining;
}

final class NotAllowed extends Failure {
  const new();
}

final class WorkerUnderAge extends Failure {
  const new();
}

final class DuplicateWorkerCode extends Failure {
  const new();
}

/// A third manual entry for the same worker on one day (ADR-0004 §3).
final class ManualLimitReached extends Failure {
  const new();
}

/// A mark inside the 2-minute cooldown. Nothing is stored (FR-ATT-05).
final class AlreadyMarked extends Failure {
  const new({required this.at, required this.direction});

  final DateTime at;
  final Direction direction;
}

final class DuplicateFace extends Failure {
  const new({required this.workerId});

  final String workerId;
}

final class InvalidLicenceKey extends Failure {
  const new();
}

final class NoInternet extends Failure {
  const new();
}

final class NotFound extends Failure {
  const new();
}

final class Unexpected extends Failure {
  const new([this.message]);

  final String? message;
}

/// A correction whose OUT time is not after the IN time.
final class InvalidCorrection extends Failure {
  const new();
}

/// The admin JWT expired or was revoked on the server.
final class SessionEnded extends Failure {
  const new();
}

/// The backup passphrase did not decrypt the archive.
final class BadPassphrase extends Failure {
  const new();
}

/// The backup archive is damaged or incomplete.
final class BackupCorrupt extends Failure {
  const new();
}

/// The hash chains or manifest in a backup archive do not verify.
final class BackupTampered extends Failure {
  const new();
}

/// Restore was attempted on an install that already has data.
final class InstallNotEmpty extends Failure {
  const new();
}

/// Thrown by a repository when the back end refuses an action for a reason
/// the app understands (cooldown, manual limit, ...). Use cases catch it and
/// turn it back into a [Failure] result.
class FailureException implements Exception {
  const new(this.failure);

  final Failure failure;

  @override
  String toString() => 'FailureException($failure)';
}

package synnks.credenza.settings

import cats.syntax.all.*
import fs2.io.file.Path

import java.nio.file.InvalidPathException

private[credenza] opaque type BrokerDirectoryPath = Path

private[credenza] object BrokerDirectoryPath {
  // FS2's resolve normalizes before the filesystem can follow symlinks preceding "..".
  private def join(base: Path, name: String): Path =
    Path.fromNioPath(base.toNioPath.resolve(name))

  private[settings] def default(home: Path): BrokerDirectoryPath = join(home, ".credenza/run").absolute

  def resolve(value: String, base: Path = Path("")): Option[BrokerDirectoryPath] =
    Either
      .catchOnly[InvalidPathException](join(base, value).absolute)
      .toOption
      .filterNot(_ => value.isBlank)

  extension (directory: BrokerDirectoryPath) {
    def path: Path   = directory
    def socket: Path = join(directory, "broker.sock")
    def lock: Path   = join(directory, "lock")
  }
}

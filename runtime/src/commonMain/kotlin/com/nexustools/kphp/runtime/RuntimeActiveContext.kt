package com.nexustools.kphp.runtime

internal expect fun currentPhpContextOrNull(): PhpContext?

internal expect fun setCurrentPhpContext(context: PhpContext?): PhpContext?

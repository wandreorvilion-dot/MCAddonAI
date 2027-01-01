package com.offtec.claudeterminal

import android.os.Environment
import java.io.File

/** Pasta do usuario em Download/ALFORGE, visivel dentro do Linux em /root/ALFORGE. */
object UserFolder {
    private val SUB = listOf("Projetos", "Downloads", "PDFs", "Documentos", "Imagens", "APKs")

    fun dir(): File = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "ALFORGE")

    fun create(): Boolean = runCatching {
        val base = dir()
        SUB.forEach { File(base, it).mkdirs() }
        SUB.all { File(base, it).isDirectory } && base.canWrite()
    }.getOrDefault(false)

    fun binds(): Array<String> = if (create()) arrayOf("-b", dir().absolutePath + ":/root/ALFORGE") else emptyArray()

    val AI_NOTES = """# ALFORGE
- Responda sempre em portugues do Brasil.
- Escolha voce mesmo a linguagem e a ferramenta para cada pedido. Nao pergunte isso ao usuario.
- Ferramentas: python3, node, git, go, php, ruby, gcc, g++, make, java (JDK 21), gradle, apktool, alforge-build.
- Se faltar uma biblioteca, instale voce mesmo.
- Trabalhe (npm, compilacao) em /root/workspace.
- Copie o resultado final para /root/ALFORGE (pasta Download/ALFORGE do celular), na subpasta certa:
  Projetos, Downloads, PDFs, Documentos, Imagens ou APKs.
- Se /root/ALFORGE nao existir, avise que falta a permissao de armazenamento.
"""
}

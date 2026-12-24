package suwayomi.tachidesk.graphql.types

import suwayomi.tachidesk.graphql.server.primitives.Node

class ExtensionUserType(
    val pkgName: String,
    val isPrivateOwner: Boolean,
) : Node

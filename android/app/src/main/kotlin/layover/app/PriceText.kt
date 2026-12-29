package layover.app

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.text
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.withStyle
import layover.Trip

/** What a trip costs. The "about" of a guess is small, so that the price stays as easy to compare as the others. If [short], it's only a "~". */
@Composable
fun PriceText(
    trip: Trip, club: Boolean, style: TextStyle, small: TextStyle = MaterialTheme.typography.bodySmall,
    // With large letters, the word would leave too little room for the text beside it.
    short: Boolean = LocalDensity.current.fontScale > 1.5f,
) {
    if (short) Text(trip.shortPriceText(club), Modifier.clearAndSetSemantics { text = AnnotatedString(trip.priceText(club)) }, style = style, softWrap = false)
    else Text(trip.priceLabel(club, SpanStyle(MaterialTheme.colorScheme.onSurfaceVariant, small.fontSize, small.fontWeight)), style = style)
}

/** Like [priceText], with its "about" in [small] and always on the same line as the price. */
internal fun Trip.priceLabel(club: Boolean, small: SpanStyle): AnnotatedString = buildAnnotatedString {
    if (estimated) withStyle(small) { append("about$NBSP") }
    append(euros(price(club)))
}

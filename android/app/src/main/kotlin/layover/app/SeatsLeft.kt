package layover.app

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import layover.Seats

/** "Only 2 seats left at this price" in white on red, which can be read on every sky and isn't taken for other news. */
@Composable
fun SeatsLeft(seats: Seats, modifier: Modifier = Modifier) = Text(
    seats.text(),
    modifier.padding(vertical = 3.dp).background(MaterialTheme.colorScheme.error, RoundedCornerShape(8.dp)).padding(horizontal = 8.dp, vertical = 3.dp),
    style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onError,
)

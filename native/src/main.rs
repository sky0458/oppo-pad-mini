use std::io::{self, BufRead, Write};

fn main() -> Result<(), Box<dyn std::error::Error>> {
    let mut output = io::BufWriter::new(io::stdout().lock());
    for line in io::stdin().lock().lines() {
        let line = line?;
        let values = line.split_whitespace().map(str::parse::<i32>)
            .collect::<Result<Vec<_>, _>>()?;
        let block: [i32; 64] = values.try_into()
            .map_err(|_| io::Error::new(io::ErrorKind::InvalidData, "expected 64 coefficients"))?;
        let samples = mvs_idct_prototype::idct_optimized(&block);
        for (i, sample) in samples.iter().enumerate() {
            if i != 0 { write!(output, " ")?; }
            write!(output, "{sample}")?;
        }
        writeln!(output)?;
    }
    output.flush()?;
    Ok(())
}

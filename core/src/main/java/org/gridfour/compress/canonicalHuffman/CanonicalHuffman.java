/* --------------------------------------------------------------------
 *
 * The MIT License
 *
 * Copyright (C) 2026  Gary W. Lucas.

 * Permission is hereby granted, free of charge, to any person obtaining a copy
 * of this software and associated documentation files (the "Software"), to deal
 * in the Software without restriction, including without limitation the rights
 * to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
 * copies of the Software, and to permit persons to whom the Software is
 * furnished to do so, subject to the following conditions:
 *
 * The above copyright notice and this permission notice shall be included in
 * all copies or substantial portions of the Software.
 *
 * THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
 * IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
 * FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
 * AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
 * LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
 * OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN
 * THE SOFTWARE.
 * ---------------------------------------------------------------------
 */

 /*
 * -----------------------------------------------------------------------
 *
 * Revision History:
 * Date     Name         Description
 * ------   ---------    -------------------------------------------------
 * 03/2026  G. Lucas     Initial implementation
 *
 * Notes:
 *
 * -----------------------------------------------------------------------
 */
package org.gridfour.compress.canonicalHuffman;

import java.io.PrintStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import org.gridfour.io.BitInputState;
import org.gridfour.io.BitInputStore;
import org.gridfour.io.BitOutputStore;
import org.gridfour.util.GridfourConstants;

/**
 * An implementation of the canonical Huffman encoding customized for
 * storing integer data in the Gridfour Virtual Raster Store (GVRS) API.
 * While traditional Huffman encoders operate on text defined by bytes,
 * this implementation operates over integer values.
 * <p>
 * When the Gridfour API stores raster data, it uses a predictor-based system
 * in which values in a raster are predicted by the values of neighboring
 * cells. The resulting residuals are typically of small magnitude with
 * the majority falling near zero. To support that pattern, this class
 * uses canonical Huffman codes to represent values in the range -128 to 127.
 * Values outside this range are represented using special escape-codes
 * in which additional, non-compressed, bits are added the output.
 */
public class CanonicalHuffman {

  /**
   * The number of symbols defined by the Gridfour implementation of
   * canonical Huffman coding. Symbols are assigned values starting
   * with zero, giving a range of values from zero to N_SYMBOLS_TOTAL-1.
   * An array dimensions to N_SYMBOLS_TOTAL is sufficient to hold one element
   * per symbol.
   */
  static final int N_SYMBOLS_TOTAL = 260;

  private static final int N_SYMBOLS_STANDARD = 256;
  private static final int I_NULL_DATA_CODE = 256;
  private static final int I_ESCAPE_1BYTE = 257;
  private static final int I_ESCAPE_2BITS = 258;
  private static final int I_END_OF_TEXT = 259;

  final private SymbolNode[] symbolNodes;

  // The following counts are used for computing entropy when
  // analyzing the effectiveness of a compressed format.
  final private int[] count2bit = new int[4];
  final private int[] count8bit = new int[256];

  private int nSymbolsInText;
  private int nUniqueSymbols;

  private int nBitsInText;
  private int nBitsInCodeTable;
  private int nBitsInEncoding;
  private int escapeCountBits2;
  private int escapeCountBits4;
  private int escapeCountBits6;
  private int escapeCountBits8;
  private int escapeCountBits16;
  private int escapeCountBits24;

  private boolean maxCodeLengthLimited;

  /**
   * Standard constructor.
   */
  public CanonicalHuffman() {
    symbolNodes = new SymbolNode[N_SYMBOLS_TOTAL];
    for (int i = 0; i < symbolNodes.length; i++) {
      symbolNodes[i] = new SymbolNode(i);
    }
  }

  /**
   * Clear any counts and statistics gathered during the most recent
   * input processing.
   */
  public void clear() {
    nSymbolsInText = 0;
    nUniqueSymbols = 0;
    nBitsInText = 0;
    nBitsInCodeTable = 0;
    escapeCountBits4 = 0;
    escapeCountBits4 = 0;
    escapeCountBits6 = 0;
    escapeCountBits8 = 0;
    escapeCountBits16 = 0;
    escapeCountBits24 = 0;

    maxCodeLengthLimited = false;

    for (SymbolNode symbolNode : symbolNodes) {
      symbolNode.clear();
    }

    Arrays.fill(count2bit, 0);
    Arrays.fill(count8bit, 0);
  }

  /**
   * Encodes an array of integer data using the Gridfour implementation of the
   * canonical Huffman encoding. Because this class was written to support
   * GVRS operations, it assumes that the input data (the "text")
   * is integral numerical data with the majority of values falling in the
   * range between -128 and +127 (the range of a signed byte). This
   * implementation
   * supports values that require more than a single byte representation using
   * non-compressed "escape" codes.
   *
   * @param nSymbolsInText the number of symbols to be compressed
   * @param offset the starting position within the text array
   * @param text an array of integers to be compressed.
   * @return if successful, a valid array of bytes; otherwise a null
   */
  public byte[] encode(int nSymbolsInText, int offset, int[] text) {
    BitOutputStore output = new BitOutputStore();
    encode(output, nSymbolsInText, offset, text);
    return output.getEncodedText();
  }

  /**
   * Encodes an array of integer data using the Gridfour implementation of the
   * canonical Huffman encoding. Because this class was written to support
   * GVRS operations, it assumes that the input data (the "text")
   * is integral numerical data with the majority of values falling in the
   * range between -128 and +127 (the range of a signed byte). This
   * implementation supports values that require more than a single byte
   * representation using non-compressed "escape" codes.
   *
   * @param output a valid instance to receive the compressed results.
   * @param nSymbolsInText the number of symbols to be compressed
   * @param offset the starting position within the text array
   * @param text an array of integers to be compressed.
   * @return if successful, the number of bytes in the output; otherwise, zero.
   */
  public int encode(BitOutputStore output, int nSymbolsInText, int offset, int[] text) {
    if (nUniqueSymbols > 0) {
      // this instance was used at least once before, clear it out.
      clear();
    }

    if (nSymbolsInText <= 0 || offset < 0 || text == null) {
      throw new IllegalArgumentException("Empty or null data input data");
    }
    if (nSymbolsInText + offset > text.length) {
      throw new IllegalArgumentException(
        "Text array too small for offset and symbol-count specifications");
    }

    countSymbols(nSymbolsInText, offset, text);
    TreeBuilder textTree = new TreeBuilder();
    textTree.buildTree(symbolNodes);
    maxCodeLengthLimited = textTree.isMaxCodeLengthLimited();

    int[] textCodeLengths = getCodeLengths(symbolNodes);

    buildCodeLengthTree(output, textCodeLengths);

    nBitsInCodeTable = output.getEncodedTextLength();

    // write the text
    for (int iSymbol = 0; iSymbol < nSymbolsInText; iSymbol++) {
      int symbol = text[offset+iSymbol];
      if (-128 <= symbol && symbol <= 127) {
        // the symbol is in the single-byte range
        // because we expect that these will be the substantial majority
        // of symbols we encounter, implement special coding to expedite
        // processing.
        SymbolNode node = symbolNodes[symbol + 128];
        int nFullBytesInCode = node.nBitsInCode / 8;
        for (int j = 0; j < nFullBytesInCode; j++) {
          output.appendBits(8, node.code[j]);
        }
        int remainder = node.nBitsInCode - nFullBytesInCode * 8;
        if (remainder > 0) {
          int test = node.code[nFullBytesInCode];
          for (int j = nFullBytesInCode * 8; j < node.nBitsInCode; j++) {
            output.appendBit(test & 1);
            test >>= 1;
          }
        }
      } else {
        // The symbol requires special processing for multi-byte representation
        // Based on the magnitude of the symbol, we will append one or more
        // escape sequences to follow it.
        if (-512 <= symbol && symbol <= 511) {
          // store a 8+2 bit symbol (2 escape bits)
          int target = (symbol >> 2) + 128;
          textTree.writeOneSymbol(output, target);
          textTree.writeOneSymbol(output, I_ESCAPE_2BITS);
          output.appendBits(2, symbol & 0x03);
        } else if (-2048 <= symbol && symbol <= 2047) {
          // store a 8+4 bit symbol using 2 sets of 2 escape bits
          int target = (symbol >> 4) + 128;
          textTree.writeOneSymbol(output, target);
          textTree.writeOneSymbol(output, I_ESCAPE_2BITS);
          output.appendBits(2, (symbol >> 2) & 0x03);
          textTree.writeOneSymbol(output, I_ESCAPE_2BITS);
          output.appendBits(2, symbol & 0x03);
        } else if (-8192 <= symbol && symbol <= 8191) {
          // store a 8+6 bit symbol using 3 sets of 2 escape bits
          int target = (symbol >> 6) + 128;
          textTree.writeOneSymbol(output, target);
          textTree.writeOneSymbol(output, I_ESCAPE_2BITS);
          output.appendBits(2, (symbol >> 4) & 0x03);
          textTree.writeOneSymbol(output, I_ESCAPE_2BITS);
          output.appendBits(2, (symbol >> 2) & 0x03);
          textTree.writeOneSymbol(output, I_ESCAPE_2BITS);
          output.appendBits(2, symbol & 0x03);
        } else if (-32768 <= symbol && symbol <= 32767) {
          int target = (symbol >> 8) + 128;
          textTree.writeOneSymbol(output, target);
          textTree.writeOneSymbol(output, I_ESCAPE_1BYTE);
          output.appendBits(8, symbol & 0xff);
        } else if (symbol == GridfourConstants.INT4_NULL_CODE) {
          textTree.writeOneSymbol(output, I_NULL_DATA_CODE);
        } else if (-8388608 <= symbol && symbol <= 8388607) {
          int target = (symbol >> 16) + 128;
          textTree.writeOneSymbol(output, target);
          textTree.writeOneSymbol(output, I_ESCAPE_1BYTE);
          output.appendBits(8, (symbol >> 8) & 0xff);
          textTree.writeOneSymbol(output, I_ESCAPE_1BYTE);
          output.appendBits(8, symbol & 0xff);
        } else {
          int target = (symbol >> 24) + 128;
          textTree.writeOneSymbol(output, target);
          textTree.writeOneSymbol(output, I_ESCAPE_1BYTE);
          output.appendBits(8, (symbol >> 16) & 0xff);
          textTree.writeOneSymbol(output, I_ESCAPE_1BYTE);
          output.appendBits(8, (symbol >> 8) & 0xff);
          textTree.writeOneSymbol(output, I_ESCAPE_1BYTE);
          output.appendBits(8, symbol & 0xff);
        }
      }
    }

    textTree.writeOneSymbol(output, I_END_OF_TEXT);

    nBitsInEncoding = output.getEncodedTextLength();
    nBitsInText = nBitsInEncoding - nBitsInCodeTable;
    return output.getEncodedTextLength();
  }

  private void buildCodeLengthTree(BitOutputStore output, int[] textCodeLengths) {
    LengthEncoder textCodeLengthPack = LengthEncoder.encodeLengths(
      textCodeLengths.length, textCodeLengths);

    SymbolNode[] nodes = new SymbolNode[LengthEncoder.SYMBOL_SET_SIZE + 1];
    for (int i = 0; i < nodes.length; i++) {
      nodes[i] = new SymbolNode(i);
    }

    nodes[LengthEncoder.SYMBOL_SET_SIZE].count = 1; // end-of-text
    for (int i = 0; i < textCodeLengthPack.nCodes; i++) {
      nodes[textCodeLengthPack.codes[i]].count++;
    }

    TreeBuilder codeTableTree = new TreeBuilder();
    codeTableTree.buildTree(nodes);
    int[] codeTableTreeLengths = getCodeLengths(nodes);
    LengthEncoder codeTableTreeLengthPack = LengthEncoder.encodeLengths(
      codeTableTreeLengths.length, codeTableTreeLengths);

    // Write one reserved bit for future development
    output.appendBit(0);

    // Write the non-Huffman coded introduction. This gives the
    // first set of Huffman code lengths that can be used to
    // build the code-table tree.
    LengthEncoder.writeEncodedLengths(output,
      codeTableTreeLengthPack.nCodes,
      codeTableTreeLengthPack.codes,
      codeTableTreeLengthPack.runLengths);

    // Write a canonical Huffman encoding giving the code-lengths
    // for the symbol set obtained from the input text.  The lengths from
    // this output will be used to construct the canonical Huffman encoding
    // for the main body of the text encoding.  Some of the symbols
    // to be written to the output also require extension bits to
    // specify run-lengths.
    int i;
    for (i = 0; i < textCodeLengthPack.nCodes; i++) {
      int code = textCodeLengthPack.codes[i];
      codeTableTree.writeOneSymbol(output, code);
      if (code > LengthEncoder.MAX_STANDARD_SYMBOL) {
        int runLength = textCodeLengthPack.runLengths[i];
        switch (code) {
          case LengthEncoder.REPEAT_PREV_2BITS:
            output.appendBits(2, runLength);
            break;
          case LengthEncoder.REPEAT_ZERO_3BITS:
            output.appendBits(3, runLength);
            break;
          case LengthEncoder.REPEAT_ZERO_7BITS:
            output.appendBits(7, runLength);
            break;
          default:
            break; // a failure
        }
      }
    }
  }

  /**
   * Count the symbols in the input text.
   *
   * @param nSymbolsInText the number of symbols in the text.
   * @param offset an offset to the starting position within the text
   * @param text the text
   */
  public void countSymbols(int nSymbolsInText, int offset, int[] text) {
    this.nSymbolsInText = nSymbolsInText;

    symbolNodes[I_END_OF_TEXT].count = 1;
    for (int iSymbol = 0; iSymbol < nSymbolsInText; iSymbol++) {
      int symbol = text[iSymbol + offset];
      if (-128 <= symbol && symbol <= 127) {
        // the symbol is in the range of standard (one byte) symbols
        int target = symbol + 128;
        symbolNodes[target].count++;
      } else if (-512 <= symbol && symbol <= 511) {
        // count 8+2 bit symbol with one 2-bit escape sequence
        int target = (symbol >> 2) + 128;
        escapeCountBits2++;
        symbolNodes[I_ESCAPE_2BITS].count++;
        symbolNodes[target].count++;
        count2bit[(symbol >> 2) & 0x03]++;
      } else if (-2048 <= symbol && symbol <= 2047) {
        // count 8+4 bit symbol as 2 sets of 2-bit escape sequences
        int target = (symbol >> 4) + 128;
        escapeCountBits4++;
        symbolNodes[I_ESCAPE_2BITS].count += 2;
        symbolNodes[target].count++;
        count2bit[(symbol >> 2) & 0x03]++;
        count2bit[symbol & 0x03]++;
      } else if (-8192 <= symbol && symbol <= 8191) {
        // count 8+6 bit symbol as 3 sets of 2-bit escape sequences
        int target = (symbol >> 6) + 128;
        escapeCountBits6++;
        symbolNodes[I_ESCAPE_2BITS].count += 3;
        symbolNodes[target].count++;
        count2bit[(symbol >> 4) & 0x03]++;
        count2bit[(symbol >> 2) & 0x03]++;
        count2bit[symbol & 0x03]++;
      } else if (-32768 <= symbol && symbol <= 32767) {
        // count 8+8 bit symbol with one 8-bit escape sequence
        int target = (symbol >> 8) + 128;
        escapeCountBits8++;
        symbolNodes[I_ESCAPE_1BYTE].count++;
        symbolNodes[target].count++;
        count8bit[(symbol >> 8) & 0xff]++;
      } else if (symbol == GridfourConstants.INT4_NULL_CODE) {
        symbolNodes[I_NULL_DATA_CODE].count++;
      } else if (-8388608 <= symbol && symbol <= 8388607) {
        int target = (symbol >> 16) + 128;
        escapeCountBits16++;
        symbolNodes[I_ESCAPE_1BYTE].count += 2;
        symbolNodes[target].count++;
        count8bit[(symbol >> 8) & 0xff]++;
        count8bit[(symbol >> 16) & 0xff]++;
      } else {
        int target = (symbol >> 24) + 128;
        escapeCountBits24++;
        symbolNodes[I_ESCAPE_1BYTE].count += 3;
        symbolNodes[target].count++;
        count8bit[(symbol >> 8) & 0xff]++;
        count8bit[(symbol >> 16) & 0xff]++;
        count8bit[(symbol >> 24) & 0xff]++;
      }
    }

    for (SymbolNode node : symbolNodes) {
      if (node.count > 0) {
        nUniqueSymbols++;
      }
    }
  }

  int[] getCodeLengths(SymbolNode[] nodes) {
    int[] result = new int[nodes.length];
    for (int i = 0; i < nodes.length; i++) {
      result[i] = nodes[i].nBitsInCode;
    }
    return result;
  }

  /**
   * Decodes an input bit store containing data compressed in the Gridfour
   * implementation of canonical Huffman coding.
   * <p>
   * The number of symbols to be read from the source may be less than
   * the number of symbols available in the text, but must not exceed it.
   *
   * @param input a valid bit source positioned at the beginning of the
   * canonical Huffman code sequence
   * @param nSymbolsInText the number of symbols to be read from the source.
   * @param text a location to store the output data.
   * @return if successful, true; otherwise, false.
   */
  public boolean decode(BitInputStore input, int nSymbolsInText, int[] text) {
    if (nUniqueSymbols > 0) {
      // this instance was used at least once before, clear it out.
      clear();
    }
    if (nSymbolsInText <= 0) {
      return false;
    }

    // Read the one reserved bit (not currently used)
    input.getBit();

    int[] codeTableLengths = new int[LengthEncoder.SYMBOL_SET_SIZE + 1];
    LengthEncoder.readEncodedLengths(input, LengthEncoder.SYMBOL_SET_SIZE + 1, codeTableLengths);

    CanonHuffTreeDecoder codeTable = new CanonHuffTreeDecoder(codeTableLengths, false);
    int[] textTreeLengths = new int[N_SYMBOLS_TOTAL + 1];
    codeTable.decodeTree(input, N_SYMBOLS_TOTAL, textTreeLengths);
    nBitsInCodeTable = input.getPosition();

    CanonHuffTreeDecoder textTree = new CanonHuffTreeDecoder(textTreeLengths, true);
    nUniqueSymbols = textTree.nUniqueSymbols;
    decodeText(textTree, input, nSymbolsInText, text);

    return true;
  }

  private static final int mask[] = new int[9];

  static {
    // mask[0] = 00000000
    // mask[1] = 00000001
    // mask[2] = 00000011
    // mask[3] = 00000111
    // etc.
    int m = 1;
    for (int i = 1; i < mask.length; i++) {
      mask[i] = m;
      m = (m << 1) | 1;
    }
  }

  boolean decodeText(CanonHuffTreeDecoder textTree, BitInputStore input, int nSymbolsInText, int[] text) {
    int[] firstCode = textTree.firstCode;
    int[] maxCode = textTree.maxCode;
    int[] firstSymbolIndex = textTree.firstSymbolIndex;
    int[] connellSymbol = textTree.connellSymbol;
    int[] qLen = textTree.qLen;
    int[] qSymbol = textTree.qSymbol;
    int[] qBits = textTree.qBits;
    int iSymbol = 0;
    int prior = 0;
    int bit;
    int bits;
    int symbol;

    // This loop terminates on an end of text.  We take this approach
    // because the last symbol in the encoding could be an escape code
    // which modifies the prior value.
    // In the loop that follows, we have integrated the logic from
    // BitInputStore.getBit() and .getBits(n) into the code here.
    // In testing, we found improvements both for eliminating
    // frequent calls to obtain input bits.   Initially, we treated
    // the state variables -- source, scratch, nBitsInScratch, and sIndex --
    // as member elements.  Later we found some improvement in treating them
    // as local variables.
    BitInputState state = input.getState();
    byte[] source = state.source;  // the bit-input source
    int sIndex = state.sIndex; // source index, next byte to be read
    int scratch = state.scratch;
    int nBitsInScratch = state.nBitsInScratch;

    int reserveByteCount = source.length - 2;
    while(iSymbol<nSymbolsInText){
      // bit = input.getByte() -------------------------
      if (nBitsInScratch < 8) {
        // This is the only case where the loop might try to claim more bits
        // than stored in the bit source.  Because we are grabbing at least 8 bits to
        // support the quick-entry index, we might be requesting more than
        // the number of bits left in the source. Normal Huffman code navigation
        // takes one bit at a time and would not request more bits than are in the
        // source.  But here we need to test for a source array overrun.  If the logic
        // requests more than the available bits, it is okay to allow them
        // to go to zero.
        //    Also, for those cases where we get into this conditional block, we
        // will be performing 2 conditional checks: one for nBitsInScratch<8
        // and one for the size of the source array.  To reduce conditional checks,
        // we try to reduce the number of times we get into this block by taking
        // more than just 8 bits.
        if (sIndex < reserveByteCount) {
          int temp = (source[sIndex] & 0xff) | ((source[sIndex + 1] & 0xff) << 8) | ((source[sIndex + 2] & 0xff) << 16);
          scratch |= (temp << nBitsInScratch);
          nBitsInScratch += 24;
          sIndex += 3;
        } else if (sIndex < source.length) {
          // there are at least one and maybe 2 bytes left in the source array.
          scratch |= ((source[sIndex++] & 0xff) << nBitsInScratch);
          nBitsInScratch += 8;
        } else {
          // we've overrun the source array.  just let the extra bits
          // be treated as zero.
          nBitsInScratch += 8;
        }
      }

      int test = scratch & 0xff;
      int testLen = qLen[test];
      if (testLen <= 8) {
        symbol = qSymbol[test];
        scratch >>= testLen;
        nBitsInScratch -= testLen;
      } else {
        // the quick-entry tables navigated the first 8 bits of the code,
        // but the code is longer than 8 bits. Now jump ahead and then
        // access the source coding one bit at a time using Connell's algorithm.
        int codeVal = qBits[test];
        int length = 8;
        scratch >>= 8;
        nBitsInScratch -= 8;
        while (true) {
          // bit = input.getBit() -------------------------
          if (nBitsInScratch == 0) {
            scratch = source[sIndex++] & 0xff;
            nBitsInScratch = 8;
          }
          bit = scratch & 1;
          scratch >>= 1;
          nBitsInScratch--;

          codeVal = (codeVal << 1) | bit;
          length++;
          if (codeVal <= maxCode[length]) {
            int offset = codeVal - firstCode[length];
            symbol = connellSymbol[firstSymbolIndex[length] + offset];
            break;
          }
        }
      }

      if (symbol < N_SYMBOLS_STANDARD) {
        symbol -= 128;
        text[iSymbol++] = symbol;
        prior = symbol;
      } else {
        switch (symbol) {
          case I_ESCAPE_2BITS:
            // bits = input.getBits(2) -------------------------------------
            // in 75% of the cases, there will be enough bits to meet requirement
            if (nBitsInScratch < 2) {
              scratch = ((source[sIndex++] & 0xff) << nBitsInScratch) | scratch;
              nBitsInScratch += 8;
            }
            bits = scratch & 0x03;
            scratch >>= 2;
            nBitsInScratch -= 2;
            // ------------------------------------------------
            prior = (prior << 2) | bits;
            text[iSymbol - 1] = prior;
            break;
          case I_ESCAPE_1BYTE:
            // bits = input.getByte() -----------------------
            if (nBitsInScratch == 0) {
              // note that the value of nBitsInScratch will remain as nBitsInScratch = 0;
              // scratch is already invalid, and it will remain so.
              bits = source[sIndex++] & 0xff;
            } else {
              if (nBitsInScratch < 8) {
                scratch = ((source[sIndex++] & 0xff) << nBitsInScratch) | scratch;
                nBitsInScratch += 8;
              }

              bits = scratch & 0xff;
              scratch >>= 8;
              nBitsInScratch -= 8;
            }
            // -------------------------------------------------
            prior = (prior << 8) | bits;
            text[iSymbol - 1] = prior;
            break;
          case I_NULL_DATA_CODE:
            prior = GridfourConstants.INT4_NULL_CODE;
            text[iSymbol++] = GridfourConstants.INT4_NULL_CODE;
            break;
          case I_END_OF_TEXT:
            //iSymbol = nSymbolsInText;
            input.setState(sIndex, scratch, nBitsInScratch);
            return true;
          default:
            break;
        }
      }
    }

    // There is a complication in the Gridfour format in that the escape symbols
    // modify the previous value.  So we don't really know that the input
    // is fully processed unless we reach an end-of-text or exhaust the input
    // bit stream. If the next symbol in the bit stream is an escape symbol,
    // we need to read it and process it. Also, if we get here, there might also
    // be an end-of-text in the bit stream. The end-of-text needs to be consumed
    // because there are cases where multiple, distinct integer sequences may be
    // concatenated into the bit stream (as in the case of the LSOP format).
    //    This design choice is based on keeping the above loop as efficient
    // as possible. But it has the consequence that the following code repeats
    // some of the logic that was given above.  Since it is only reading a small
    // number of symbols, less emphasis is given to efficiency
    //    In the loop below, we use the local variables (scratch, nBit, etc.) to
    // serve as a way of "peeking" at the content of the bit stream without
    // modifying it. Then we record the state variables only when they are
    // actually processed.  If the logic encounters one of the "ordinary", non-escape,
    // symbols, it will break the loop but will not "consume" that symbol.
    while (true) {
      input.setState(sIndex, scratch, nBitsInScratch);
      int codeVal = 0;
      int length = 0;
      symbol = 0;
      while (true) {
        // int bit = GvrsBitInputGetBit(input); -------------------------------
        if (nBitsInScratch == 0) {
          if (sIndex == source.length) {
            // all bits in the input stream have been consumed.
            // no further processing is required
            return true; //  iSymbol;
          }
          scratch = source[sIndex++]&0xff;
          nBitsInScratch = 8;
        }
        bit = scratch & 0x01;
        scratch >>= 1;
        nBitsInScratch--;
        // end of GetBit() ----------------------------------------------------
        codeVal = (codeVal << 1) | bit;
        length++;
        if (codeVal <= maxCode[length]) {
          int offset = codeVal - firstCode[length];
          symbol = connellSymbol[firstSymbolIndex[length] + offset];
          break;
        }
      }

      switch (symbol) {
        case I_ESCAPE_2BITS:
          // bits = GvrsBitInputGetBits(input, 2);  ------------------------------
          if (nBitsInScratch < 2) {
            scratch |= ((source[sIndex++]&0xff) << nBitsInScratch);
            nBitsInScratch += 8;
          }
          bits = scratch & 0x03;
          scratch >>= 2;
          nBitsInScratch -= 2;
          // end of GetBits(2) --------------------------------------------
          prior = (prior << 2) | bits;
          text[iSymbol - 1] = prior;
          break;
        case I_ESCAPE_1BYTE:
          // bits = GvrsBitInputGetByte(input);  ---------------------------------
          if (nBitsInScratch < 8) {
            scratch |= ((source[sIndex++]&0xff) << nBitsInScratch);
            nBitsInScratch += 8;
          }
          bits = scratch & 0xff;
          scratch >>= 8;
          nBitsInScratch -= 8;
          // end of GetByte -------------------------------------------------
          prior = (prior << 8) | bits;
          text[iSymbol - 1] = prior;
          break;
        case I_END_OF_TEXT:
          // loop reached the end of text.  We will need to record the
          // state variables, but processing is otherwise complete.
          input.setState(sIndex, scratch, nBitsInScratch);
          return true;
        default:
          // any remaining symbols would be part of a different encoding that
          // would be concatenated to this one...  just end the loop without
          // recording the state variables.
          return true;
      }
    }

  }

  /**
   * Print diagnostics describing the results of the most recently
   * encoded text.
   *
   * @param ps a valid instance to receive the output.
   */
  public void printDiagnostics(PrintStream ps) {

    if (nBitsInEncoding == 0) {
      ps.println("No data encoded");
      return;
    }

    ps.println("Storage for Huffman Encoding");
    ps.format("  Symbols in text:    %12d%n", nSymbolsInText);
    ps.format("  Unique symbols:     %12d%n", this.nUniqueSymbols);
    ps.format("  Bits in code table: %12d%n", nBitsInCodeTable);
    ps.format("  Bits in text:       %12d%n", nBitsInText);
    ps.format("  Bits in encoding:   %12d   (%d bytes) %n",
      nBitsInEncoding, (nBitsInEncoding + 7) / 8);
    ps.format("  Bits per symbol:       %12.4f%n",
      (double) nBitsInEncoding / (double) nSymbolsInText);
    ps.format("  Code length truncated:       %s%n ", maxCodeLengthLimited ? "true" : "false");
    ps.println();
    ps.println("Escape sequences");
    ps.format("   4 bits: %8d%n", escapeCountBits4);
    ps.format("   8 bits: %8d%n", escapeCountBits8);
    ps.format("  16 bits: %8d%n", escapeCountBits16);
    ps.format("  24 bits: %8d%n", escapeCountBits24);
  }

  /**
   * A diagnostic tool for printing out the canonical Huffman code
   * sequences for each symbol.
   *
   * @param ps a valid instance to receive the output.
   */
  public void printCodeBits(PrintStream ps) {
    List<SymbolNode> sortNodes = new ArrayList<>();
    for (SymbolNode symbolNode : symbolNodes) {
      if (symbolNode.count > 0) {
        sortNodes.add(symbolNode);
      }
    }

    Comparator<SymbolNode> countSymbolComp = new Comparator<SymbolNode>() {
      @Override
      public int compare(SymbolNode o1, SymbolNode o2) {
        int test = Integer.compare(o1.nBitsInCode, o2.nBitsInCode);
        if (test == 0) {
          test = Integer.compare(o1.symbol, o2.symbol);
        }
        return test;
      }
    };

    Collections.sort(sortNodes, countSymbolComp);

    for (SymbolNode node : sortNodes) {
      BitOutputStore output = new BitOutputStore();
      int nFullBytesInCode = node.nBitsInCode / 8;
      for (int j = 0; j < nFullBytesInCode; j++) {
        output.appendBits(8, node.code[j]);
      }
      int remainder = node.nBitsInCode - nFullBytesInCode * 8;
      if (remainder > 0) {
        int test = node.code[nFullBytesInCode];
        for (int j = nFullBytesInCode * 8; j < node.nBitsInCode; j++) {
          output.appendBit(test & 1);
          test >>= 1;
        }
      }

      byte[] encoding = output.getEncodedText();
      BitInputStore input = new BitInputStore(encoding);
      ps.format("%4d %9d %3d    ",
        node.symbol, node.count, node.nBitsInCode);
      for (int j = 0; j < node.nBitsInCode; j++) {
        int bit = input.getBit();
        ps.format("%d", bit);
      }
      ps.format("%n");
    }
    ps.flush();
  }

  /**
   * Get the number of bits required to store the code-table
   * section of the encoded text. This class populates a value for this
   * method when input data is processed by the encode method or the
   * countSymbols method.
   *
   * @return if populated, a positive integer; otherwise, zero.
   */
  public int getBitsInCodeTableCount() {
    return nBitsInCodeTable;
  }

  /**
   * Get the number of unique symbols identified in the most recently
   * encoded text. This value includes special symbols such as the
   * end-of-text code defined by this class.
   * <p>
   * In the case of integer values outside the range of a single
   * byte (-128 to +127), a value is treated as a symbol in the range
   * 0 to 255 followed by a non-Huffman encoded set of "escape bits".
   *
   * @return a positive integer in the range 0 to N_SYMBOLS_TOTAL.
   */
  public int getUniqueSymbolCount() {
    return nUniqueSymbols;
  }

  /**
   * Gets the total number of symbols counted from the most recent input
   * set, including special symbols and the end-of-text symbol.
   *
   * @return a positive integer value.
   */
  public int getTotalSymbolCount() {
    int n = 0;
    for (SymbolNode symbolNode : symbolNodes) {
      n += symbolNode.count;
    }
    return n;
  }

  /**
   * Gets the number of escape bits needed to represent the most recently
   * encoded Huffman text. This class populates a value for this
   * method when input data is processed by the encode method or the
   * countSymbols method. If neither of these methods was called,
   * the return value for this method is undefined.
   *
   * @return a positive integer.
   */
  public int getEscapeBitCountTotal() {
    return escapeCountBits2 * 2
      + escapeCountBits4 * 4
      + escapeCountBits8 * 8
      + escapeCountBits16 * 16
      + escapeCountBits24 * 24;
  }

  /**
   * Gets a two-dimensional integer array giving the number of escape bits
   * needed to represent the most recently encoded Huffman text.
   * The array is organized by the length of each escape sequences.
   * Result index [0][j] gives the number of bits for the jth sequence.
   * Result index [1][j] gives the number of times that particular escape
   * sequence was used. To compute the total number of bits used for all
   * incidences of a particular escape sequence, multiply the two matching
   * result values.
   * <br>
   * Note that when data compresses well, the larger magnitude escape
   * sequences will be used only infrequently.
   * <br>
   * This class populates a values for this method when input data is processed
   * by the encode method or the countSymbols method. If neither of these
   * methods was called, the return value for this method will consist of
   * value bit lengths paired with zero-counts.
   *
   * @return a two dimension array giving bit lengths and counts.
   */
  public int[][] getEscapeBitCounts() {
    int[][] r = new int[2][];
    r[0] = new int[]{2, 4, 6, 8, 16, 24};
    r[1] = new int[]{
      escapeCountBits2,
      escapeCountBits4,
      escapeCountBits6,
      escapeCountBits8,
      escapeCountBits16,
      escapeCountBits24};
    return r;
  }

  /**
   * Gets the entropy based on the most recently processed sample.
   *
   * @return a positive floating-point value; zero if no-data is available.
   */
  public double getEntropy() {
    if (this.nSymbolsInText == 0) {
      return 0;
    }
    double e = 0;
    double e2 = 0;
    double e8 = 0;
    double d = getTotalSymbolCount();
    for (SymbolNode symbolNode : symbolNodes) {
      int n = symbolNode.count;
      if (n > 0) {
        double p = n / d;
        e += p * Math.log(p);
      }
    }

    // The contribution from the escape sequences is based on the
    // conditional probability of each potential value in the escape-bit sets.
    // So we use the product of the probability of the escape symbol,
    // followed by the individual contributions for each possible escape
    // bit set.
    if (symbolNodes[I_ESCAPE_2BITS].count > 0) {
      double n2 = symbolNodes[I_ESCAPE_2BITS].count;
      double p = n2 / d;
      for (int j = 0; j < count2bit.length; j++) {
        if (count2bit[j] > 0) {
          double q = (double) count2bit[j] / n2; // conditional p(j|i4)
          e2 += p * q * Math.log(q);
        }
      }
    }

    if (symbolNodes[I_ESCAPE_1BYTE].count > 0) {
      double n8 = symbolNodes[I_ESCAPE_1BYTE].count;
      double p = n8 / d;
      for (int j = 0; j < count8bit.length; j++) {
        if (count8bit[j] > 0) {
          double q = (double) count8bit[j] / n8; // conditional p(j|i8)
          e8 += p * q * Math.log(q);
        }
      }
    }

    return -(e + e2 + e8) / Math.log(2.0);
  }

}

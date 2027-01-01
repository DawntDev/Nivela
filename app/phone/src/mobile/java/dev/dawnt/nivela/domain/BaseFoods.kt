// SPDX-License-Identifier: GPL-3.0-or-later
package dev.dawnt.nivela.domain

/**
 * Un alimento cotidiano que viene con la app, por 100 g o ml. Los valores son los de USDA SR Legacy (dominio
 * público); [fdc] es su número en FoodData Central, para poder comprobarlos.
 */
private class BaseFood(
    val key: String, val fdc: Int, val serving: Double, val carbs: Double, val kcal: Double, val protein: Double, val fat: Double,
    val fiber: Double?, val sugars: Double?, val es: String, val en: String, val countries: Set<String>, val liquid: Boolean, val local: Map<String, String>,
)

private fun base(
    key: String, fdc: Int, serving: Double, carbs: Double, kcal: Double, protein: Double, fat: Double, fiber: Double?, sugars: Double?,
    es: String, en: String, countries: String = "", liquid: Boolean = false, local: Map<String, String> = emptyMap(),
) = BaseFood(key, fdc, serving, carbs, kcal, protein, fat, fiber, sugars, es, en, countries.split(' ').filterTo(HashSet()) { it.isNotEmpty() }, liquid, local)

/**
 * Los de [country], primero los propios. USDA cuenta la fibra dentro de los carbohidratos, como las etiquetas de
 * Estados Unidos; en los demás países se resta, para que la cifra sea la que la persona ve en sus etiquetas.
 */
fun baseFoods(country: FoodCountry, spanish: Boolean): List<Food> {
    val code = country.name
    return (REGIONAL.filter { code in it.countries } + EVERYWHERE).map {
        val carbs = if (country == FoodCountry.US) it.carbs else (it.carbs - (it.fiber ?: 0.0)).coerceAtLeast(0.0)
        Food(
            "base:${it.key}", if (spanish) it.local[code] ?: it.es else it.en,
            Facts(it.serving, it.kcal, round1(carbs), it.sugars?.let { sugars -> round1(minOf(sugars, carbs)) }, it.fiber?.let(::round1), round1(it.protein), round1(it.fat)),
            liquid = it.liquid, origin = FoodOrigin.Base,
        )
    }
}

private val EVERYWHERE = listOf(
    base("rice", 168878, 150.0, 28.17, 130.0, 2.69, 0.28, 0.4, 0.05, "Arroz blanco cocido", "Cooked white rice"),
    base("white-bread", 174924, 28.0, 49.42, 266.0, 8.85, 3.33, 2.7, 5.67, "Pan de molde blanco", "White sliced bread", local = mapOf("MX" to "Pan de caja blanco", "CO" to "Pan tajado blanco", "AR" to "Pan lactal blanco")),
    base("whole-bread", 172688, 32.0, 42.71, 252.0, 12.45, 3.5, 6.0, 4.34, "Pan de molde integral", "Whole-wheat sliced bread", local = mapOf("MX" to "Pan de caja integral", "CO" to "Pan tajado integral", "AR" to "Pan lactal integral")),
    base("pasta", 169737, 140.0, 30.86, 158.0, 5.8, 0.93, 1.8, 0.56, "Pasta cocida", "Cooked pasta"),
    base("oats", 173904, 40.0, 67.7, 379.0, 13.15, 6.52, 10.1, 0.99, "Avena en hojuelas, seca", "Rolled oats, dry", local = mapOf("ES" to "Copos de avena, secos")),
    base("corn-flakes", 174648, 30.0, 88.01, 384.0, 5.9, 0.91, 2.7, 7.84, "Hojuelas de maíz", "Corn flakes", local = mapOf("ES" to "Copos de maíz", "AR" to "Copos de maíz")),
    base("potato", 170440, 167.0, 20.01, 86.0, 1.71, 0.1, 1.8, 0.89, "Papa cocida", "Boiled potato", local = mapOf("ES" to "Patata cocida")),
    base("fries", 170698, 117.0, 41.44, 312.0, 3.43, 14.73, 3.8, 0.3, "Papas fritas", "French fries", local = mapOf("MX" to "Papas a la francesa", "CO" to "Papas a la francesa", "ES" to "Patatas fritas")),
    base("crisps", 169677, 28.0, 53.83, 532.0, 6.39, 33.98, 3.1, 0.33, "Papas de bolsa", "Potato chips", local = mapOf("ES" to "Patatas de bolsa")),
    base("corn", 169999, 100.0, 20.98, 96.0, 3.41, 1.5, 2.4, 4.54, "Maíz cocido", "Cooked sweet corn", local = mapOf("MX" to "Elote cocido", "CO" to "Mazorca cocida", "AR" to "Choclo cocido", "CL" to "Choclo cocido", "PE" to "Choclo cocido")),
    base("lentils", 172421, 150.0, 20.13, 116.0, 9.02, 0.38, 7.9, 1.8, "Lentejas cocidas", "Cooked lentils"),
    base("chickpeas", 173757, 150.0, 27.42, 164.0, 8.86, 2.59, 7.6, 4.8, "Garbanzos cocidos", "Cooked chickpeas"),
    base("milk", 171265, 240.0, 4.8, 61.0, 3.15, 3.25, 0.0, 5.05, "Leche entera", "Whole milk", liquid = true),
    base("milk-light", 171267, 240.0, 4.8, 50.0, 3.3, 1.98, 0.0, 5.06, "Leche semidescremada", "Reduced-fat milk (2%)", liquid = true, local = mapOf("ES" to "Leche semidesnatada")),
    base("milk-chocolate", 170879, 240.0, 10.34, 83.0, 3.17, 3.39, 0.8, 9.54, "Leche con chocolate", "Chocolate milk", liquid = true, local = mapOf("ES" to "Batido de chocolate")),
    base("yogurt", 171284, 125.0, 4.66, 61.0, 3.47, 3.25, 0.0, 4.66, "Yogur natural", "Plain yogurt", local = mapOf("MX" to "Yogurt natural", "PE" to "Yogurt natural", "CO" to "Yogurt natural", "CL" to "Yogurt natural")),
    base("yogurt-fruit", 171285, 125.0, 19.05, 102.0, 4.37, 1.08, 0.0, 19.05, "Yogur con fruta", "Fruit yogurt", local = mapOf("MX" to "Yogurt con fruta", "PE" to "Yogurt con fruta", "CO" to "Yogurt con fruta", "CL" to "Yogurt con fruta")),
    base("egg", 173424, 50.0, 1.12, 155.0, 12.58, 10.61, 0.0, 1.12, "Huevo duro", "Hard-boiled egg"),
    base("apple", 171688, 182.0, 13.81, 52.0, 0.26, 0.17, 2.4, 10.39, "Manzana", "Apple"),
    base("banana", 173944, 118.0, 22.84, 89.0, 1.09, 0.33, 2.6, 12.23, "Plátano", "Banana", local = mapOf("CO" to "Banano", "AR" to "Banana", "BR" to "Banana")),
    base("orange", 169097, 131.0, 11.75, 47.0, 0.94, 0.12, 2.4, 9.35, "Naranja", "Orange"),
    base("grapes", 174683, 100.0, 18.1, 69.0, 0.72, 0.16, 0.9, 15.48, "Uvas", "Grapes"),
    base("strawberries", 167762, 150.0, 7.68, 32.0, 0.67, 0.3, 2.0, 4.89, "Fresas", "Strawberries", local = mapOf("AR" to "Frutillas", "CL" to "Frutillas")),
    base("watermelon", 167765, 280.0, 7.55, 30.0, 0.61, 0.15, 0.4, 6.2, "Sandía", "Watermelon"),
    base("pineapple", 169124, 165.0, 13.12, 50.0, 0.54, 0.12, 1.4, 9.85, "Piña", "Pineapple", local = mapOf("AR" to "Ananá")),
    base("mango", 169910, 165.0, 14.98, 60.0, 0.82, 0.38, 1.6, 13.66, "Mango", "Mango"),
    base("avocado", 171705, 75.0, 8.53, 160.0, 2.0, 14.66, 6.7, 0.66, "Aguacate", "Avocado", local = mapOf("AR" to "Palta", "CL" to "Palta", "PE" to "Palta")),
    base("cola", 174852, 355.0, 10.36, 42.0, 0.0, 0.25, 0.0, 9.94, "Refresco de cola", "Cola", liquid = true, local = mapOf("AR" to "Gaseosa cola", "CO" to "Gaseosa cola", "PE" to "Gaseosa cola", "CL" to "Bebida cola")),
    base("orange-juice", 169098, 240.0, 10.4, 45.0, 0.7, 0.2, 0.2, 8.4, "Jugo de naranja", "Orange juice", liquid = true, local = mapOf("ES" to "Zumo de naranja")),
    base("apple-juice", 167771, 240.0, 11.3, 46.0, 0.1, 0.13, 0.2, 9.62, "Jugo de manzana", "Apple juice", liquid = true, local = mapOf("ES" to "Zumo de manzana")),
    base("beer", 168746, 355.0, 3.55, 43.0, 0.46, 0.0, 0.0, 0.0, "Cerveza", "Beer", liquid = true, local = mapOf("ES" to "Cerveza")),
    base("sugar", 169655, 4.0, 99.98, 387.0, 0.0, 0.0, 0.0, 99.8, "Azúcar", "Sugar"),
    base("honey", 169640, 21.0, 82.4, 304.0, 0.3, 0.0, 0.2, 82.12, "Miel", "Honey"),
    base("jam", 169641, 20.0, 68.86, 278.0, 0.37, 0.07, 1.1, 48.5, "Mermelada", "Jam"),
    base("cookies-sandwich", 172718, 36.0, 71.0, 464.0, 5.21, 19.14, 2.9, 40.67, "Galletas de chocolate rellenas", "Chocolate sandwich cookies"),
    base("cookies-plain", 168014, 30.0, 74.1, 446.0, 6.9, 13.8, 1.1, 23.3, "Galletas dulces sencillas", "Plain sweet biscuits", local = mapOf("MX" to "Galletas tipo María", "ES" to "Galletas tipo María")),
    base("crackers", 172746, 15.0, 74.05, 418.0, 9.46, 8.64, 2.8, 1.29, "Galletas saladas", "Saltine crackers"),
    base("croissant", 174987, 57.0, 45.8, 406.0, 8.2, 21.0, 2.6, 11.26, "Cruasán", "Croissant", local = mapOf("MX" to "Cuernito", "AR" to "Medialuna", "CL" to "Medialuna")),
    base("doughnut", 174993, 60.0, 57.4, 417.0, 4.5, 19.9, 2.2, 31.92, "Dona de chocolate", "Chocolate doughnut", local = mapOf("ES" to "Dónut de chocolate")),
    base("milk-chocolate-bar", 167587, 25.0, 59.4, 535.0, 7.65, 29.66, 3.4, 51.5, "Chocolate con leche", "Milk chocolate"),
    base("dark-chocolate", 170272, 25.0, 52.42, 579.0, 6.12, 38.31, 8.0, 36.71, "Chocolate negro 60 %", "Dark chocolate 60%", local = mapOf("MX" to "Chocolate amargo 60 %", "AR" to "Chocolate amargo 60 %", "CL" to "Chocolate amargo 60 %", "PE" to "Chocolate amargo 60 %", "CO" to "Chocolate amargo 60 %")),
    base("ice-cream", 167575, 66.0, 23.6, 207.0, 3.5, 11.0, 0.7, 21.22, "Helado de vainilla", "Vanilla ice cream"),
    base("pizza", 173292, 107.0, 33.33, 266.0, 11.39, 9.69, 2.3, 3.58, "Pizza de queso", "Cheese pizza"),
    base("hamburger", 170717, 105.0, 30.28, 264.0, 12.92, 10.09, 1.3, 6.03, "Hamburguesa sencilla", "Plain hamburger"),
)

private val REGIONAL = listOf(
    base("corn-tortilla", 175036, 30.0, 44.64, 218.0, 5.7, 2.85, 6.3, 0.88, "Tortilla de maíz", "Corn tortilla", "MX US"),
    base("flour-tortilla", 175037, 30.0, 49.38, 306.0, 8.2, 7.99, 3.5, 3.71, "Tortilla de harina", "Flour tortilla", "MX US"),
    base("beans-pinto", 175200, 130.0, 26.22, 143.0, 9.01, 0.65, 9.0, 0.34, "Frijoles cocidos", "Cooked pinto beans", "MX US PE"),
    base("beans-refried", 172438, 120.0, 13.55, 90.0, 4.98, 2.01, 3.7, 0.54, "Frijoles refritos", "Refried beans", "MX US"),
    base("bolillo", 175031, 70.0, 52.7, 293.0, 9.9, 4.3, 2.3, 1.77, "Bolillo", "Crusty bread roll", "MX"),
    base("pan-dulce", 167935, 63.0, 56.38, 367.0, 9.42, 11.58, 2.3, 12.5, "Pan dulce", "Mexican sweet bread", "MX"),
    base("tamale", 168067, 142.0, 15.75, 174.0, 7.35, 9.04, 2.4, 0.46, "Tamal de puerco", "Pork tamale", "MX US"),
    base("tamale-corn", 167664, 166.0, 26.68, 186.0, 3.48, 7.21, 3.2, 7.42, "Tamal de elote", "Corn tamale", "MX"),
    base("quesadilla", 169035, 100.0, 24.11, 368.0, 15.93, 23.08, 1.7, 2.21, "Quesadilla de queso", "Cheese quesadilla", "MX US"),
    base("tostada", 172800, 13.0, 63.49, 476.0, 6.41, 21.79, 6.7, 1.5, "Tostada de maíz", "Corn taco shell", "MX US"),
    base("burrito", 172038, 109.0, 32.92, 206.0, 6.48, 6.22, null, null, "Burrito de frijoles", "Bean burrito", "MX US"),
    base("tortilla-chips", 167558, 28.0, 67.78, 472.0, 7.1, 20.68, 5.4, 0.78, "Totopos", "Tortilla chips", "MX US"),
    base("nopales", 169388, 85.0, 3.28, 15.0, 1.35, 0.05, 2.0, 1.12, "Nopales cocidos", "Cooked nopales", "MX"),
    base("papaya", 169926, 145.0, 10.82, 43.0, 0.47, 0.26, 1.7, 7.82, "Papaya", "Papaya", "MX CO PE BR"),
    base("guava", 173044, 55.0, 14.32, 68.0, 2.55, 0.95, 5.4, 8.92, "Guayaba", "Guava", "MX CO BR"),
    base("sweet-potato", 168484, 150.0, 17.72, 76.0, 1.37, 0.14, 2.5, 5.74, "Camote cocido", "Boiled sweet potato", "MX US CL PE AR CO BR", local = mapOf("AR" to "Batata cocida", "CO" to "Batata cocida", "BR" to "Batata doce (camote cocido)")),
    base("plantain-baked", 169131, 120.0, 41.37, 155.0, 1.52, 0.16, 2.2, 21.33, "Plátano macho horneado", "Baked ripe plantain", "MX CO PE", local = mapOf("CO" to "Plátano maduro asado", "PE" to "Plátano maduro al horno")),
    base("plantain-fried", 168199, 60.0, 49.17, 309.0, 1.5, 11.81, 3.5, 3.63, "Plátano verde frito", "Fried green plantain", "CO PE", local = mapOf("CO" to "Patacón")),
    base("rice-pudding", 168063, 130.0, 24.92, 146.0, 3.2, 3.69, 0.5, 15.26, "Arroz con leche", "Rice pudding", "MX ES CO PE CL AR"),
    base("flan", 167574, 120.0, 22.78, 145.0, 4.53, 4.03, 0.0, 22.78, "Flan", "Crème caramel", "MX ES CO PE CL AR"),
    base("gelatin", 169596, 120.0, 14.19, 60.0, 1.22, 0.0, 0.0, 13.49, "Gelatina preparada", "Prepared gelatin dessert", "MX CO PE CL US", local = mapOf("CL" to "Jalea preparada")),
    base("dulce-de-leche", 173461, 20.0, 55.35, 315.0, 6.84, 7.35, 0.0, 49.74, "Dulce de leche", "Dulce de leche", "MX CO AR CL PE BR", local = mapOf("MX" to "Cajeta o dulce de leche", "CO" to "Arequipe", "CL" to "Manjar", "PE" to "Manjar blanco", "BR" to "Doce de leite (dulce de leche)")),
    base("condensed-milk", 171275, 38.0, 54.4, 321.0, 7.91, 8.7, 0.0, 54.4, "Leche condensada", "Sweetened condensed milk", "MX ES CO PE BR"),
    base("mango-nectar", 167785, 240.0, 13.12, 51.0, 0.11, 0.06, 0.3, 12.45, "Néctar de mango", "Mango nectar", "MX CO PE", liquid = true),
    base("peach-nectar", 168185, 240.0, 11.93, 50.0, 0.21, 0.51, 0.1, 11.16, "Néctar de durazno", "Peach nectar", "CL AR", liquid = true),
    base("french-bread", 172675, 60.0, 51.88, 272.0, 10.75, 2.42, 2.2, 4.62, "Barra de pan", "French bread", "ES FR AR CL PE BR CO", local = mapOf("FR" to "Baguette", "AR" to "Pan francés", "CL" to "Marraqueta", "PE" to "Pan francés", "CO" to "Pan francés", "BR" to "Pão francês (pan francés)")),
    base("beans-white", 175203, 150.0, 25.09, 139.0, 9.73, 0.35, 6.3, 0.34, "Judías blancas cocidas", "Cooked white beans", "ES FR", local = mapOf("FR" to "Alubias blancas cocidas")),
    base("sponge-cake", 172706, 38.0, 61.0, 290.0, 5.4, 2.7, 0.5, 36.66, "Bizcocho", "Sponge cake", "ES"),
    base("melba", 174977, 10.0, 76.6, 390.0, 12.1, 3.2, 6.3, 0.94, "Pan tostado de paquete", "Melba toast", "ES FR", local = mapOf("ES" to "Biscotes", "FR" to "Biscotes")),
    base("peach", 169928, 150.0, 9.54, 39.0, 0.91, 0.25, 1.5, 8.39, "Durazno", "Peach", "ES FR AR CL", local = mapOf("ES" to "Melocotón", "FR" to "Melocotón")),
    base("mandarin", 169105, 88.0, 13.34, 53.0, 0.81, 0.31, 1.8, 10.58, "Mandarina", "Mandarin", "ES AR CL PE"),
    base("pear", 169118, 178.0, 15.23, 57.0, 0.36, 0.14, 3.1, 9.75, "Pera", "Pear", "ES FR DE GB AR CL"),
    base("kiwi", 168153, 69.0, 14.66, 61.0, 1.14, 0.52, 3.0, 8.99, "Kiwi", "Kiwi", "ES FR CL DE"),
    base("couscous", 169700, 150.0, 23.22, 112.0, 3.79, 0.16, 1.4, 0.1, "Cuscús cocido", "Cooked couscous", "ES FR"),
    base("arepa", 168070, 98.0, 37.14, 219.0, 5.48, 5.38, 2.6, 0.87, "Arepa", "Arepa", "CO"),
    base("empanada", 167660, 89.0, 31.19, 335.0, 11.31, 18.37, 2.0, 1.84, "Empanada de carne", "Beef empanada", "CO AR CL", local = mapOf("CL" to "Empanada de carne frita")),
    base("cassava-raw", 169985, 100.0, 38.06, 160.0, 1.36, 0.28, 1.8, 1.7, "Yuca, pesada en crudo", "Cassava, raw weight", "CO PE BR", local = mapOf("BR" to "Mandioca (yuca), pesada en crudo")),
    base("beans-cranberry", 173736, 150.0, 24.46, 136.0, 9.34, 0.46, 8.6, null, "Frijoles rojos cocidos", "Cooked cranberry beans", "CO CL AR", local = mapOf("CO" to "Fríjol cargamanto cocido", "CL" to "Porotos cocidos", "AR" to "Porotos cocidos")),
    base("polenta", 168867, 40.0, 79.45, 370.0, 7.11, 1.75, 3.9, 1.61, "Polenta, seca", "Polenta, dry", "AR"),
    base("water-crackers", 171856, 30.0, 72.81, 384.0, 7.14, 7.14, 7.1, 0.0, "Galletitas de agua", "Water crackers", "AR GB", local = mapOf("GB" to "Galletas de agua")),
    base("quinoa", 168917, 185.0, 21.3, 120.0, 4.4, 1.92, 2.8, 0.87, "Quinua cocida", "Cooked quinoa", "PE CL"),
    base("rye-bread", 172684, 45.0, 48.3, 259.0, 8.5, 3.3, 5.8, 3.85, "Pan de centeno", "Rye bread", "DE"),
    base("broetchen", 175031, 55.0, 52.7, 293.0, 9.9, 4.3, 2.3, 1.77, "Panecillo (Brötchen)", "Bread roll (Brötchen)", "DE"),
    base("pretzel", 169064, 85.0, 69.39, 338.0, 8.2, 3.1, 1.7, 0.25, "Brezel (pretzel blando)", "Soft pretzel", "DE US", local = mapOf("US" to "Pretzel blando")),
    base("egg-noodles", 168919, 160.0, 25.16, 138.0, 4.54, 2.07, 1.2, 0.4, "Pasta de huevo cocida", "Cooked egg noodles", "DE"),
    base("sauerkraut", 169279, 140.0, 4.28, 19.0, 0.91, 0.14, 2.9, 1.78, "Chucrut", "Sauerkraut", "DE"),
    base("rusk", 174981, 10.0, 72.3, 407.0, 13.5, 7.2, null, null, "Zwieback (pan tostado dulce)", "Rusk (Zwieback)", "DE"),
    base("crispbread", 172739, 10.0, 82.2, 366.0, 7.9, 1.3, 16.5, 1.07, "Pan crujiente de centeno", "Rye crispbread", "DE"),
    base("mash", 168555, 200.0, 16.81, 113.0, 1.86, 4.22, 1.5, 1.43, "Puré de papa", "Mashed potato", "DE FR GB US CL AR"),
    base("baked-beans", 175182, 200.0, 21.14, 94.0, 4.75, 0.37, 4.1, 7.96, "Alubias en salsa de tomate", "Baked beans", "GB US"),
    base("english-muffin", 172761, 57.0, 44.8, 223.0, 8.7, 2.0, 4.6, 1.56, "Muffin inglés", "English muffin", "GB US"),
    base("porridge", 173905, 234.0, 12.0, 71.0, 2.54, 1.52, 1.7, 0.27, "Avena cocida con agua", "Porridge made with water", "GB US"),
    base("jacket-potato", 170111, 173.0, 21.15, 93.0, 2.5, 0.13, 2.2, 1.18, "Papa asada con piel", "Baked potato with skin", "GB US"),
    base("fish-fingers", 174195, 84.0, 21.66, 277.0, 11.01, 16.23, 1.5, 1.65, "Palitos de pescado", "Fish fingers", "GB"),
    base("pitta", 174915, 60.0, 55.7, 275.0, 9.1, 1.2, 2.2, 1.3, "Pan de pita", "Pitta bread", "GB FR DE"),
    base("peas", 170420, 80.0, 15.63, 84.0, 5.36, 0.22, 5.5, 5.93, "Chícharos cocidos", "Cooked peas", "GB"),
    base("bagel", 174899, 99.0, 52.38, 264.0, 10.56, 1.32, 1.6, 8.43, "Bagel", "Bagel", "US"),
    base("pancake", 175006, 40.0, 36.7, 194.0, 5.2, 2.5, 1.3, null, "Hot cake", "Pancake", "US MX"),
    base("waffle", 175038, 39.0, 42.98, 285.0, 6.47, 9.7, 2.2, 4.91, "Waffle congelado", "Frozen waffle", "US"),
    base("cornbread", 174909, 60.0, 54.46, 330.0, 6.59, 9.58, 2.3, 16.05, "Pan de maíz", "Cornbread", "US"),
    base("mac-cheese", 173342, 200.0, 17.28, 149.0, 5.6, 6.41, 1.1, 1.53, "Macarrones con queso", "Macaroni and cheese", "US"),
    base("corn-dog", 173345, 75.0, 26.96, 250.0, 8.57, 12.02, 1.0, 7.54, "Banderilla (corn dog)", "Corn dog", "US"),
    base("blueberry-muffin", 172765, 57.0, 53.0, 375.0, 4.49, 16.07, 1.1, 31.47, "Panquecito de arándanos", "Blueberry muffin", "US GB"),
    base("granola-bar", 167542, 25.0, 64.4, 471.0, 10.1, 19.8, 5.3, 28.57, "Barra de granola", "Granola bar", "US"),
    base("popcorn", 167959, 24.0, 77.78, 387.0, 12.94, 4.54, 14.5, 0.87, "Palomitas naturales", "Air-popped popcorn", "US MX"),
    base("peanut-butter", 172470, 32.0, 22.31, 598.0, 22.21, 51.36, 5.0, 10.49, "Crema de cacahuate", "Peanut butter", "US"),
    base("maple-syrup", 169661, 20.0, 67.04, 260.0, 0.04, 0.06, 0.0, 60.46, "Jarabe de maple", "Maple syrup", "US"),
    base("burger-bun", 172796, 43.0, 50.12, 279.0, 9.77, 3.91, 1.8, 7.28, "Pan de hamburguesa", "Hamburger bun", "US"),
    base("beans-black", 173735, 140.0, 23.71, 132.0, 8.86, 0.54, 8.7, 0.32, "Frijoles negros cocidos", "Cooked black beans", "BR MX CO", local = mapOf("BR" to "Feijão preto (frijoles negros cocidos)")),
)
